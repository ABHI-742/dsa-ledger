package com.abhi.dsaledger.review;

import java.util.List;
import java.util.Map;

import com.abhi.dsaledger.auth.CurrentUser;
import jakarta.validation.Valid;
import jakarta.validation.constraints.Max;
import jakarta.validation.constraints.Min;
import jakarta.validation.constraints.NotBlank;
import jakarta.validation.constraints.NotNull;
import jakarta.validation.constraints.Pattern;
import jakarta.validation.constraints.Size;
import org.springframework.http.HttpStatus;
import org.springframework.security.core.annotation.AuthenticationPrincipal;
import org.springframework.security.oauth2.jwt.Jwt;
import org.springframework.validation.annotation.Validated;
import org.springframework.web.bind.annotation.DeleteMapping;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.PutMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.ResponseStatus;
import org.springframework.web.bind.annotation.RestController;

/** Spaced repetition: attempts, what is due for review, and per-problem notes. The caller's own data only. */
@RestController
@Validated
public class ReviewController {

    static final String SLUG = "[a-z0-9-]{1,100}";

    /** {@code rating}: 1 again, 2 hard, 3 good, 4 easy. */
    public record AttemptRequest(@NotBlank @Pattern(regexp = SLUG) String slug,
                                 @NotNull ReviewService.Outcome outcome,
                                 @Min(0) @Max(600) Integer minutes,
                                 @NotNull @Min(1) @Max(4) Integer rating) {
    }

    public record NoteBody(@NotNull @Size(max = 4000) String note) {
    }

    private final ReviewService reviews;

    public ReviewController(ReviewService reviews) {
        this.reviews = reviews;
    }

    @PostMapping("/api/me/attempts")
    @ResponseStatus(HttpStatus.CREATED)
    public ReviewService.Recorded attempt(@AuthenticationPrincipal Jwt jwt, @Valid @RequestBody AttemptRequest req) {
        return reviews.attempt(CurrentUser.id(jwt), req.slug(), req.outcome(), req.minutes(), req.rating());
    }

    @GetMapping("/api/me/attempts")
    public List<ReviewService.Attempt> attempts(@AuthenticationPrincipal Jwt jwt,
                                                @RequestParam(required = false) @Pattern(regexp = SLUG) String slug,
                                                @RequestParam(required = false) @Min(1) Long before,
                                                @RequestParam(defaultValue = "50") @Min(1) @Max(200) int limit) {
        return reviews.attempts(CurrentUser.id(jwt), slug, before, limit);
    }

    @GetMapping("/api/me/reviews")
    public List<ReviewService.Due> due(@AuthenticationPrincipal Jwt jwt,
                                       @RequestParam(defaultValue = "20") @Min(1) @Max(100) int limit) {
        return reviews.due(CurrentUser.id(jwt), limit);
    }

    @GetMapping("/api/me/reviews/summary")
    public ReviewService.Summary summary(@AuthenticationPrincipal Jwt jwt) {
        return reviews.summary(CurrentUser.id(jwt));
    }

    @GetMapping("/api/me/notes/{slug}")
    public Map<String, Object> note(@AuthenticationPrincipal Jwt jwt, @PathVariable @Pattern(regexp = SLUG) String slug) {
        return Map.of("slug", slug, "note", reviews.note(CurrentUser.id(jwt), slug).orElse(""));
    }

    @PutMapping("/api/me/notes/{slug}")
    @ResponseStatus(HttpStatus.NO_CONTENT)
    public void saveNote(@AuthenticationPrincipal Jwt jwt, @PathVariable @Pattern(regexp = SLUG) String slug,
                         @Valid @RequestBody NoteBody body) {
        if (body.note().isBlank()) {
            reviews.deleteNote(CurrentUser.id(jwt), slug);
        } else {
            reviews.saveNote(CurrentUser.id(jwt), slug, body.note());
        }
    }

    @DeleteMapping("/api/me/notes/{slug}")
    @ResponseStatus(HttpStatus.NO_CONTENT)
    public void deleteNote(@AuthenticationPrincipal Jwt jwt, @PathVariable @Pattern(regexp = SLUG) String slug) {
        reviews.deleteNote(CurrentUser.id(jwt), slug);
    }
}
