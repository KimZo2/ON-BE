package com.KimZo2.Back.domain.guest;

import com.KimZo2.Back.global.dto.ApiResponse;
import com.KimZo2.Back.global.exception.CustomException;
import com.KimZo2.Back.global.exception.ErrorCode;
import jakarta.servlet.http.HttpServletRequest;
import jakarta.servlet.http.HttpServletResponse;
import lombok.RequiredArgsConstructor;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RestController;
import org.springframework.web.bind.annotation.RequestParam;

import java.util.UUID;

@RestController
@RequiredArgsConstructor
public class GuestController {
    private final GuestSessions sessions;

    public record Profile(UUID guestId, String nickname, int avatar) {}

    @PostMapping("/guest/session")
    public ApiResponse<Profile> session(HttpServletRequest request, HttpServletResponse response,
                                        @RequestParam(required = false) String visit) {
        // Browsers must pass the configured CORS preflight for this custom header.
        if (!"1".equals(request.getHeader("X-ON-Guest"))) throw new CustomException(ErrorCode.ACCESS_DENIED);
        GuestSession guest = sessions.getOrCreate(request, response, "1".equals(visit));
        return ApiResponse.onSuccess(new Profile(guest.playerId(), guest.nickname(), guest.avatar()));
    }
}
