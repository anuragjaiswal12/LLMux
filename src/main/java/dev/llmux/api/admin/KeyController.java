package dev.llmux.api.admin;

import dev.llmux.key.CreatedKey;
import dev.llmux.key.VirtualKeyService;
import jakarta.validation.Valid;
import org.springframework.http.HttpStatus;
import org.springframework.web.bind.annotation.*;

@RestController
@RequestMapping("/api/keys")
public class KeyController {

    private final VirtualKeyService virtualKeyService;

    public KeyController(VirtualKeyService virtualKeyService){
        this.virtualKeyService = virtualKeyService;
    }

    @PostMapping
    @ResponseStatus(HttpStatus.CREATED)
    public CreatedKey create(@Valid @RequestBody CreateKeyRequest request){
        return virtualKeyService.create(request);
    }

    @PostMapping("/{id}/revoke")
    @ResponseStatus(HttpStatus.NO_CONTENT)
    public void revoke(@PathVariable long id){
        virtualKeyService.revoke(id);
    }

    @PutMapping("/{id}")
    @ResponseStatus(HttpStatus.NO_CONTENT)
    public void update(@PathVariable long id, @Valid @RequestBody UpdateKeyRequest request){
        virtualKeyService.updateLimits(id, request);
    }
}
