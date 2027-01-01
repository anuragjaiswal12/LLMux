package dev.llmux.api.admin;

import dev.llmux.api.error.GatewayException;
import dev.llmux.usage.UsageLog;
import dev.llmux.usage.UsageLogService;
import jakarta.validation.constraints.Max;
import jakarta.validation.constraints.Min;
import org.springframework.format.annotation.DateTimeFormat;
import org.springframework.http.HttpStatus;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;

import java.time.OffsetDateTime;
import java.util.List;

@RestController
@RequestMapping("/api/usage")
public class UsageController {

    private static final int DEFAULT_DAYS = 7;

    private final UsageLogService usageLogService;

    public UsageController(UsageLogService usageLogService){
        this.usageLogService = usageLogService;
    }

    @GetMapping("/logs")
    public List<UsageLog> logs(
            @RequestParam long keyId,
            @RequestParam(required = false) @DateTimeFormat(iso = DateTimeFormat.ISO.DATE_TIME) OffsetDateTime from,
            @RequestParam(required = false) @DateTimeFormat(iso = DateTimeFormat.ISO.DATE_TIME) OffsetDateTime to,
            @RequestParam(defaultValue = "100") @Min(1) @Max(1000) int limit
    ){
        OffsetDateTime end = to != null ? to : OffsetDateTime.now();
        OffsetDateTime start = from != null ? from : end.minusDays(DEFAULT_DAYS);

        if(!start.isBefore(end)){
            throw new GatewayException(
                    HttpStatus.BAD_REQUEST,
                    "invalid_request_error",
                    "'from' must be before 'to'"
            );
        }
        return usageLogService.find(keyId, start, end, limit);
    }
}
