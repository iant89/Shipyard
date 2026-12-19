package dev.shipyard.files;

import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.DeleteMapping;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PutMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;

/** Narrow API for editing the build and startup files which Shipyard understands. */
@RestController
@RequestMapping("/api/applications/{id}/build-files")
public class ApplicationFileController {
    public record SaveRequest(String path, String content) {}

    private final ApplicationFileService files;

    public ApplicationFileController(ApplicationFileService files) {
        this.files = files;
    }

    @GetMapping
    ApplicationFileService.Workspace list(@PathVariable String id) {
        return files.list(id);
    }

    @PutMapping
    ApplicationFileService.SaveResult save(@PathVariable String id, @RequestBody SaveRequest req) {
        if (req == null) return files.save(id, null, null);
        return files.save(id, req.path(), req.content());
    }

    @DeleteMapping
    ResponseEntity<Void> reset(@PathVariable String id, @RequestParam String path) {
        files.reset(id, path);
        return ResponseEntity.noContent().build();
    }
}
