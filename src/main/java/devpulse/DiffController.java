package devpulse;

import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.RestController;

@RestController
class DiffController {

    private final DiffService diffs;

    DiffController(DiffService diffs) {
        this.diffs = diffs;
    }

    @GetMapping("/events/{delivery}/diff")
    Diff diff(@PathVariable String delivery) {
        return diffs.diffFor(delivery);
    }
}
