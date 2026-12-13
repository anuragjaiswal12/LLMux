package dev.llmux.api.admin;

import dev.llmux.key.VirtualKeyService;
import dev.llmux.team.Team;
import dev.llmux.team.TeamService;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.webmvc.test.autoconfigure.WebMvcTest;
import org.springframework.http.MediaType;
import org.springframework.test.context.bean.override.mockito.MockitoBean;
import org.springframework.test.web.servlet.MockMvc;

import static org.mockito.Mockito.when;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;

@WebMvcTest(controllers = TeamController.class, properties = "llmux.admin-key=test-admin-key")
public class AdminAuthTest {

    @Autowired
    MockMvc mvc;

    @MockitoBean
    TeamService teamService;

    @MockitoBean
    VirtualKeyService virtualKeyService;    // ApiKeyAuthFilter is part of every @WebMvcTest slice

    @Test
    void wrongAdminKeyIs401() throws Exception{
        mvc.perform(
                post("/api/admin/teams")
                        .header("Authorization", "Bearer Wrong")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"name\": \"demo\"}")
        )
                .andExpect(status().isUnauthorized())
                .andExpect(jsonPath("$.error.type").value("invalid_admin_key"));
    }

    @Test
    void correctAdminKeyCreatesTeam() throws Exception{
        when(teamService.create("demo")).thenReturn(new Team(1, "demo"));
        mvc.perform(
                post("/api/admin/teams")
                        .header("Authorization", "Bearer test-admin-key")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"name\": \"demo\"}")
        )
                .andExpect(status().isCreated())
                .andExpect(jsonPath("$.id").value(1));
    }
}
