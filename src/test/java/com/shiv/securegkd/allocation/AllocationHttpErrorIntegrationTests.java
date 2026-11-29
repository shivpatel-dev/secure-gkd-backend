package com.shiv.securegkd.allocation;

import com.shiv.securegkd.ApiError;
import com.shiv.securegkd.RequestCorrelationFilter;
import com.shiv.securegkd.allocation.outbox.AllocationOutboxRepository;
import com.shiv.securegkd.game.Game;
import com.shiv.securegkd.game.GameRepository;
import com.shiv.securegkd.gamekey.GameKey;
import com.shiv.securegkd.gamekey.GameKeyRepository;
import com.shiv.securegkd.idempotency.IdempotencyRecordRepository;
import java.time.Instant;
import java.util.List;
import java.util.UUID;
import javax.sql.DataSource;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.test.system.CapturedOutput;
import org.springframework.boot.test.system.OutputCaptureExtension;
import org.springframework.boot.test.web.client.TestRestTemplate;
import org.springframework.http.HttpEntity;
import org.springframework.http.HttpHeaders;
import org.springframework.http.HttpStatus;
import org.springframework.http.MediaType;
import org.springframework.http.ResponseEntity;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.security.oauth2.jose.jws.MacAlgorithm;
import org.springframework.security.oauth2.jwt.JwsHeader;
import org.springframework.security.oauth2.jwt.JwtClaimsSet;
import org.springframework.security.oauth2.jwt.JwtEncoder;
import org.springframework.security.oauth2.jwt.JwtEncoderParameters;
import org.springframework.test.annotation.DirtiesContext;

import static org.assertj.core.api.Assertions.assertThat;

@SpringBootTest(
        webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT,
        properties = "server.address=127.0.0.1"
)
@DirtiesContext
@ExtendWith(OutputCaptureExtension.class)
class AllocationHttpErrorIntegrationTests {

    private static final String ALLOCATION_PATH = "/api/games/{gameCode}/allocations";
    private static final String CLIENT_REQUEST_ID = "TEST_ONLY_CLIENT_REQUEST_ID";

    @Autowired
    private TestRestTemplate http;
    @Autowired
    private JwtEncoder jwtEncoder;
    @Autowired
    private DataSource dataSource;
    @Autowired
    private JdbcTemplate jdbcTemplate;
    @Autowired
    private GameRepository gameRepository;
    @Autowired
    private GameKeyRepository gameKeyRepository;
    @Autowired
    private AllocationRepository allocationRepository;
    @Autowired
    private IdempotencyRecordRepository idempotencyRecordRepository;
    @Autowired
    private AllocationOutboxRepository allocationOutboxRepository;

    @Test
    void expectedHttpFailuresLeavePostgresqlStateIntactAndAllowReplay(CapturedOutput output) throws Exception {
        try (var connection = dataSource.getConnection()) {
            assertThat(connection.getMetaData().getDatabaseProductName()).isEqualTo("PostgreSQL");
        }

        String fixtureId = UUID.randomUUID().toString();
        String missingGameCode = "missing-" + fixtureId;
        String originalKey = "original-" + fixtureId;
        String missingRequestKey = "missing-request-" + fixtureId;
        String exhaustedRequestKey = "exhausted-request-" + fixtureId;
        Game game = gameRepository.saveAndFlush(new Game("stock-" + fixtureId, "Allocation HTTP error fixture"));
        try {
            GameKey key = gameKeyRepository.saveAndFlush(new GameKey(game, "game-key-" + fixtureId));
            long initialAllocations = allocationRepository.count();
            long initialIdempotencyRecords = idempotencyRecordRepository.count();
            long initialOutboxRecords = allocationOutboxRepository.count();
            HttpHeaders headers = allocationHeaders();

            ResponseEntity<AllocationResponse> original = http.postForEntity(
                    ALLOCATION_PATH, new HttpEntity<>(new AllocationRequest(originalKey), headers),
                    AllocationResponse.class, game.getCode()
            );
            assertThat(original.getStatusCode()).isEqualTo(HttpStatus.CREATED);
            assertThat(original.getBody()).isNotNull();
            assertThat(original.getBody().keyCode()).isEqualTo(key.getCode());
            assertPersistedCounts(initialAllocations + 1, initialIdempotencyRecords + 1, initialOutboxRecords + 1);

            ResponseEntity<ApiError> missing = http.postForEntity(
                    ALLOCATION_PATH, new HttpEntity<>(new AllocationRequest(missingRequestKey), headers),
                    ApiError.class, missingGameCode
            );
            assertError(missing, HttpStatus.NOT_FOUND, "Game not found", missingGameCode);
            assertPersistedCounts(initialAllocations + 1, initialIdempotencyRecords + 1, initialOutboxRecords + 1);

            ResponseEntity<ApiError> exhausted = http.postForEntity(
                    ALLOCATION_PATH, new HttpEntity<>(new AllocationRequest(exhaustedRequestKey), headers),
                    ApiError.class, game.getCode()
            );
            assertError(exhausted, HttpStatus.CONFLICT, "No available game keys", game.getCode());
            assertPersistedCounts(initialAllocations + 1, initialIdempotencyRecords + 1, initialOutboxRecords + 1);
            assertThat(exhausted.getHeaders().getFirst(RequestCorrelationFilter.HEADER_NAME))
                    .isNotEqualTo(missing.getHeaders().getFirst(RequestCorrelationFilter.HEADER_NAME));

            ResponseEntity<AllocationResponse> replay = http.postForEntity(
                    ALLOCATION_PATH, new HttpEntity<>(new AllocationRequest(originalKey), headers),
                    AllocationResponse.class, missingGameCode
            );
            assertThat(replay.getStatusCode()).isEqualTo(HttpStatus.CREATED);
            assertThat(replay.getBody()).isEqualTo(original.getBody());
            assertPersistedCounts(initialAllocations + 1, initialIdempotencyRecords + 1, initialOutboxRecords + 1);

            assertThat(output.getAll()).doesNotContain(
                    "event=unexpected_application_failure", key.getCode(), missingRequestKey, exhaustedRequestKey
            );
        } finally {
            deleteFixture(game);
        }
    }

    private HttpHeaders allocationHeaders() {
        Instant now = Instant.now();
        JwtClaimsSet claims = JwtClaimsSet.builder()
                .subject("allocation-http-error-test")
                .issuedAt(now)
                .expiresAt(now.plusSeconds(300))
                .claim("roles", List.of("USER"))
                .build();
        JwsHeader jwsHeader = JwsHeader.with(MacAlgorithm.HS256).build();
        HttpHeaders headers = new HttpHeaders();
        headers.setBearerAuth(jwtEncoder.encode(JwtEncoderParameters.from(jwsHeader, claims)).getTokenValue());
        headers.setContentType(MediaType.APPLICATION_JSON);
        headers.set(RequestCorrelationFilter.HEADER_NAME, CLIENT_REQUEST_ID);
        return headers;
    }

    private void assertError(ResponseEntity<ApiError> response, HttpStatus status, String message, String gameCode) {
        assertThat(response.getStatusCode()).isEqualTo(status);
        assertThat(response.getHeaders().getFirst(RequestCorrelationFilter.HEADER_NAME))
                .isNotBlank()
                .isNotEqualTo(CLIENT_REQUEST_ID);
        assertThat(response.getBody()).isNotNull();
        ApiError error = response.getBody();
        assertThat(error.timestamp()).isNotNull();
        assertThat(error.status()).isEqualTo(status.value());
        assertThat(error.error()).isEqualTo(status.getReasonPhrase());
        assertThat(error.message()).isEqualTo(message);
        assertThat(error.path()).isEqualTo(ALLOCATION_PATH.replace("{gameCode}", gameCode));
        assertThat(error.fieldErrors()).isEmpty();
    }

    private void assertPersistedCounts(long allocations, long idempotencyRecords, long outboxRecords) {
        assertThat(allocationRepository.count()).as("allocations").isEqualTo(allocations);
        assertThat(idempotencyRecordRepository.count()).as("idempotency records").isEqualTo(idempotencyRecords);
        assertThat(allocationOutboxRepository.count()).as("outbox records").isEqualTo(outboxRecords);
    }

    private void deleteFixture(Game game) {
        String fixtureAllocations = """
                SELECT a.id FROM allocations a JOIN game_keys k ON a.game_key_id = k.id WHERE k.game_id = ?
                """;
        jdbcTemplate.update("DELETE FROM allocation_outbox WHERE allocation_id IN (" + fixtureAllocations + ")", game.getId());
        jdbcTemplate.update("DELETE FROM idempotency_records WHERE allocation_id IN (" + fixtureAllocations + ")", game.getId());
        jdbcTemplate.update("DELETE FROM allocations WHERE id IN (" + fixtureAllocations + ")", game.getId());
        jdbcTemplate.update("DELETE FROM game_keys WHERE game_id = ?", game.getId());
        gameRepository.delete(game);
    }
}
