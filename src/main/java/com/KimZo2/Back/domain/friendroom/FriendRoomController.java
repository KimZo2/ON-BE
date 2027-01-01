package com.KimZo2.Back.domain.friendroom;

import com.KimZo2.Back.domain.friendroom.FriendRoomService.*;
import com.KimZo2.Back.domain.roomparticipation.RoomPrincipal;
import com.KimZo2.Back.global.dto.ApiResponse;
import com.KimZo2.Back.global.exception.CustomException;
import com.KimZo2.Back.global.exception.ErrorCode;
import jakarta.servlet.http.HttpServletRequest;
import jakarta.servlet.http.HttpServletResponse;
import lombok.RequiredArgsConstructor;
import org.springframework.http.HttpHeaders;
import org.springframework.security.core.Authentication;
import org.springframework.web.bind.annotation.*;

import java.util.List;
import java.util.UUID;

@RestController
@RequestMapping("/guest/rooms")
@RequiredArgsConstructor
public class FriendRoomController {
    private static final String NO_STORE = "no-store";
    private final FriendRoomService friendRooms;
    private final RecoveryRateLimiter recoveryRateLimiter;

    @PostMapping
    public ApiResponse<CreatedRoomResponse> create(
            @RequestBody(required = false) CreateRequest body,
            @RequestHeader(value = "Idempotency-Key", required = false) String idempotencyKey,
            Authentication auth,
            HttpServletRequest request,
            HttpServletResponse response
    ) {
        response.setHeader(HttpHeaders.CACHE_CONTROL, NO_STORE);
        if (!"1".equals(request.getHeader("X-ON-Guest"))) {
            throw new CustomException(ErrorCode.ACCESS_DENIED);
        }
        RoomPrincipal guest = guestPrincipal(auth);
        return ApiResponse.onSuccess(friendRooms.create(guest, body, idempotencyKey));
    }

    @PostMapping("/invite/preview")
    public ApiResponse<PreviewResponse> preview(
            @RequestBody(required = false) PreviewRequest body,
            HttpServletResponse response
    ) {
        response.setHeader(HttpHeaders.CACHE_CONTROL, NO_STORE);
        return ApiResponse.onSuccess(friendRooms.preview(body == null ? null : body.inviteToken()));
    }

    @PostMapping("/{roomId}/invite/copy")
    public ApiResponse<CopyInviteResponse> copyInvite(
            @PathVariable UUID roomId,
            Authentication auth,
            HttpServletRequest request,
            HttpServletResponse response
    ) {
        response.setHeader(HttpHeaders.CACHE_CONTROL, NO_STORE);
        if (!"1".equals(request.getHeader("X-ON-Guest"))) {
            throw new CustomException(ErrorCode.ACCESS_DENIED);
        }
        RoomPrincipal guest = guestPrincipal(auth);
        return ApiResponse.onSuccess(friendRooms.copyInvite(guest, roomId));
    }

    @PostMapping("/{roomId}/meeting/extend")
    public ApiResponse<ExtendMeetingResponse> extendMeeting(
            @PathVariable UUID roomId,
            @RequestBody(required = false) ExtendMeetingRequest body,
            Authentication auth,
            HttpServletRequest request,
            HttpServletResponse response
    ) {
        response.setHeader(HttpHeaders.CACHE_CONTROL, NO_STORE);
        if (!"1".equals(request.getHeader("X-ON-Guest"))) {
            throw new CustomException(ErrorCode.ACCESS_DENIED);
        }
        RoomPrincipal guest = guestPrincipal(auth);
        return ApiResponse.onSuccess(friendRooms.extendMeeting(guest, roomId, body));
    }

    @GetMapping("/mine")
    public ApiResponse<List<OwnedRoomSummary>> mine(Authentication auth, HttpServletResponse response) {
        response.setHeader(HttpHeaders.CACHE_CONTROL, NO_STORE);
        RoomPrincipal guest = guestPrincipal(auth);
        return ApiResponse.onSuccess(friendRooms.listMine(guest));
    }

    @PostMapping("/{roomId}/owner/recovery-code/reissue")
    public ApiResponse<ReissueRecoveryCodeResponse> reissueRecoveryCode(
            @PathVariable UUID roomId,
            Authentication auth,
            HttpServletRequest request,
            HttpServletResponse response
    ) {
        response.setHeader(HttpHeaders.CACHE_CONTROL, NO_STORE);
        if (!"1".equals(request.getHeader("X-ON-Guest"))) {
            throw new CustomException(ErrorCode.ACCESS_DENIED);
        }
        RoomPrincipal guest = guestPrincipal(auth);
        return ApiResponse.onSuccess(friendRooms.reissueRecoveryCode(guest, roomId));
    }

    @PostMapping("/owner/recover")
    public ApiResponse<RecoverOwnershipResponse> recoverOwnership(
            @RequestBody(required = false) RecoverOwnershipRequest body,
            Authentication auth,
            HttpServletRequest request,
            HttpServletResponse response
    ) {
        response.setHeader(HttpHeaders.CACHE_CONTROL, NO_STORE);
        if (!"1".equals(request.getHeader("X-ON-Guest"))) {
            throw new CustomException(ErrorCode.ACCESS_DENIED);
        }
        RoomPrincipal guest = guestPrincipal(auth);
        if (!friendRooms.enabled()) {
            throw new CustomException(ErrorCode.ACCESS_DENIED);
        }
        String clientIp = recoveryRateLimiter.resolveClientIp(request);
        var limit = friendRooms.checkRecoveryRateLimit(guest.id(), clientIp);
        if (!limit.allowed()) {
            response.setHeader(HttpHeaders.RETRY_AFTER, String.valueOf(limit.retryAfterSeconds()));
            throw new CustomException(ErrorCode.RECOVERY_RATE_LIMITED);
        }
        return ApiResponse.onSuccess(friendRooms.recoverOwnership(guest, body));
    }

    @GetMapping("/owner/recover/operations/{operationId}")
    public ApiResponse<RecoveryOperationStatusResponse> recoveryOperationStatus(
            @PathVariable String operationId,
            Authentication auth,
            HttpServletResponse response
    ) {
        response.setHeader(HttpHeaders.CACHE_CONTROL, NO_STORE);
        RoomPrincipal guest = guestPrincipal(auth);
        return ApiResponse.onSuccess(friendRooms.getRecoveryOperationStatus(guest, operationId));
    }

    private static RoomPrincipal guestPrincipal(Authentication auth) {
        if (auth == null || !(auth.getPrincipal() instanceof RoomPrincipal user) || !user.guest()) {
            throw new CustomException(ErrorCode.ACCESS_DENIED);
        }
        return user;
    }
}
