package com.abhi.dsaledger.leaderboard;

import com.abhi.dsaledger.auth.CurrentUser;
import org.springframework.security.core.annotation.AuthenticationPrincipal;
import org.springframework.security.oauth2.jwt.Jwt;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.RequestParam;
import jakarta.validation.constraints.Max;
import jakarta.validation.constraints.Min;
import org.springframework.web.bind.annotation.RestController;

@RestController
public class LeaderboardController {

    private final LeaderboardService leaderboard;

    public LeaderboardController(LeaderboardService leaderboard) {
        this.leaderboard = leaderboard;
    }

    @GetMapping("/api/leaderboard")
    public LeaderboardService.Board global(@RequestParam(defaultValue = "50") @Min(1) @Max(200) int limit) {
        return leaderboard.global(limit);
    }

    @GetMapping("/api/leaderboard/me")
    public LeaderboardService.MyRank me(@AuthenticationPrincipal Jwt jwt) {
        return leaderboard.myRank(CurrentUser.id(jwt));
    }
}
