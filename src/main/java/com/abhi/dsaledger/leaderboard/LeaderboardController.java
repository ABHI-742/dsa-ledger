package com.abhi.dsaledger.leaderboard;

import com.abhi.dsaledger.auth.CurrentUser;
import com.abhi.dsaledger.web.ApiException;
import org.springframework.security.core.annotation.AuthenticationPrincipal;
import org.springframework.security.oauth2.jwt.Jwt;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;

@RestController
public class LeaderboardController {

    private final LeaderboardService leaderboard;

    public LeaderboardController(LeaderboardService leaderboard) {
        this.leaderboard = leaderboard;
    }

    @GetMapping("/api/leaderboard")
    public LeaderboardService.Board global(@RequestParam(defaultValue = "50") int limit) {
        if (limit < 1 || limit > 200) {
            throw ApiException.badRequest("limit must be 1..200");
        }
        return leaderboard.global(limit);
    }

    @GetMapping("/api/leaderboard/me")
    public LeaderboardService.MyRank me(@AuthenticationPrincipal Jwt jwt) {
        return leaderboard.myRank(CurrentUser.id(jwt));
    }
}
