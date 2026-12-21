package dev.llmux.key;

import dev.llmux.IntegrationTest;
import dev.llmux.api.admin.CreateKeyRequest;
import dev.llmux.api.admin.UpdateKeyRequest;
import dev.llmux.api.error.GatewayException;
import dev.llmux.budget.BudgetService;
import dev.llmux.team.Team;
import dev.llmux.team.TeamService;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.http.HttpStatus;
import org.springframework.jdbc.core.simple.JdbcClient;

import java.util.List;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

public class VirtualKeyServiceTest extends IntegrationTest {

    @Autowired
    VirtualKeyService virtualKeyService;
    @Autowired
    TeamService teamService;
    @Autowired
    BudgetService budgetService;
    @Autowired
    JdbcClient jdbc;

    @Test
    void createFindRevoke(){
        // Unique name: the database is shared by every test class in the run
        Team team = teamService.create("team-" + System.nanoTime());
        jdbc.sql("INSERT INTO models (name) VALUES ('test-model') ON CONFLICT (name) DO NOTHING").update();

        CreatedKey createdKey = virtualKeyService.create(
                new CreateKeyRequest(
                        team.id(),
                        "anurag@llmux.dev",
                        1_000_000L,
                        10,
                        10_000,
                        null,
                        List.of("test-model")
                )
        );

        assertThat(createdKey.key()).startsWith("sk-llmux-");
        assertThat(createdKey.keyPrefix()).hasSize("sk-llmux-".length() + 4);
        assertThat(createdKey.key()).startsWith(createdKey.keyPrefix());

        VirtualKey foundedKey = virtualKeyService.findByRawKey(createdKey.key()).orElseThrow();
        assertThat(foundedKey.active()).isTrue();
        assertThat(foundedKey.rpmLimit()).isEqualTo(10);
        assertThat(foundedKey.tpmLimit()).isEqualTo(10_000);
        assertThat(foundedKey.budgetLimitMicros()).isEqualTo(1_000_000);
        assertThat(foundedKey.budgetSpentMicros()).isZero();
        assertThat(foundedKey.allowedModels()).containsExactly("test-model");

        virtualKeyService.revoke(createdKey.id());
        assertThat(virtualKeyService.findByRawKey(createdKey.key()).orElseThrow().active()).isFalse();
    }

    @Test
    void unknownTeamIs400(){
        assertThatThrownBy(() -> virtualKeyService.create(
                new CreateKeyRequest(
                        999_999L,
                        null,
                        0L,
                        1,
                        1,
                        null,
                        null
                )
        )).isInstanceOf(GatewayException.class)
                .hasMessageContaining("No team");
    }

    @Test
    void updateLimitsReachesPostgresAndRedis(){
        Team team = teamService.create("team-" + System.nanoTime());
        CreatedKey createdKey = virtualKeyService.create(
                new CreateKeyRequest(
                        team.id(),
                        null,
                        1_000L,
                        10,
                        10_000,
                        null,
                        null
                )
        );
        VirtualKey before = virtualKeyService.findByRawKey(createdKey.key()).orElseThrow();

        budgetService.reserve(before, 800);         // first use: Redis now holds limit = 1000

        assertThatThrownBy(() -> budgetService.reserve(before, 800))
                .isInstanceOf(GatewayException.class);      // 800 + 800 > 1000

        virtualKeyService.updateLimits(createdKey.id(), new UpdateKeyRequest(
                2_000L,
                20,
                20_000
        ));

        VirtualKey after = virtualKeyService.findByRawKey(createdKey.key()).orElseThrow();
        assertThat(after.budgetLimitMicros()).isEqualTo(2_000);
        assertThat(after.rpmLimit()).isEqualTo(20);
        assertThat(after.tpmLimit()).isEqualTo(20_000);

        // Without the Redis write, HSETNX would keep 1000 and this would be a 402
        budgetService.reserve(after, 800);      // 800 + 800 ≤ 2000
    }

    @Test
    void updatingAnUnknownKeyIs404(){
        assertThatThrownBy(() -> virtualKeyService.updateLimits(
                999_999L,
                new UpdateKeyRequest(
                        0L,
                        1,
                        1
                )
        ))
                .isInstanceOfSatisfying(
                        GatewayException.class,
                        ex -> assertThat(ex.status()).isEqualTo(HttpStatus.NOT_FOUND)
                );

    }
}
