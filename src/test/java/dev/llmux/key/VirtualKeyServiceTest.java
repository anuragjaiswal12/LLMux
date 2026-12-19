package dev.llmux.key;

import dev.llmux.IntegrationTest;
import dev.llmux.api.admin.CreateKeyRequest;
import dev.llmux.api.error.GatewayException;
import dev.llmux.team.Team;
import dev.llmux.team.TeamService;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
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
}
