package dev.llmux.usage;

import dev.llmux.api.admin.UsageController;
import dev.llmux.key.VirtualKeyService;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.webmvc.test.autoconfigure.WebMvcTest;
import org.springframework.test.context.bean.override.mockito.MockitoBean;
import org.springframework.test.web.servlet.MockMvc;

import java.time.OffsetDateTime;
import java.util.List;

import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.verifyNoInteractions;
import static org.mockito.Mockito.when;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;

@WebMvcTest(controllers = UsageController.class, properties = "llmux.admin-key=test-admin-key")
public class UsageControllerTest {

    private static final String ADMIN = "Bearer test-admin-key";

    @Autowired
    MockMvc mvc;

    @MockitoBean
    UsageLogService usageLogService;
    @MockitoBean
    VirtualKeyService virtualKeyService;        // ApiKeyAuthFilter is part of every @WebMvcTest slice

    @Test
    void withoutTheAdminKeyIs401() throws Exception{
        mvc.perform(get("/api/usage/logs?keyId=5"))
                .andExpect(status().isUnauthorized());
        verifyNoInteractions(usageLogService);
    }

    @Test
    void returnsTheKeysLogs() throws Exception{
        UsageLog usageLog = new UsageLog(
                "req-1",
                5,
                4,
                "m",
                "ollama",
                "success",
                10,
                5,
                6,
                false,
                100,
                OffsetDateTime.parse("2026-12-29T18:09:24Z")
        );

        when(
                usageLogService.find(
                    eq(5L),
                    any(),
                    any(),
                    eq(100)
                )
        ).thenReturn(List.of(usageLog));

        mvc.perform(
                get("/api/usage/logs?keyId=5")
                        .header("Authorization", ADMIN)
        )
                .andExpect(status().isOk())
                .andExpect(jsonPath("$[0].requestId").value("req-1"))
                .andExpect(jsonPath("$[0].costMicros").value(6));
    }

    @Test
    void fromAfterToIs400() throws Exception{
        mvc.perform(
                get("/api/usage/logs?keyId=5&from=2026-12-30T00:00:00Z&to=2026-12-29T00:00:00Z")
                        .header("Authorization", ADMIN)
        )
                .andExpect(status().isBadRequest())
                .andExpect(jsonPath("$.error.type").value("invalid_request_error"));

        verifyNoInteractions(usageLogService);
    }
}
