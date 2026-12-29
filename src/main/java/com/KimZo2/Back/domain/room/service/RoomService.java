package com.KimZo2.Back.domain.room.service;

import com.KimZo2.Back.domain.member.repository.MemberRepository;
import com.KimZo2.Back.domain.room.dto.RoomCreateDTO;
import com.KimZo2.Back.domain.room.dto.RoomCreated;
import com.KimZo2.Back.domain.guest.GuestRoom;
import com.KimZo2.Back.domain.room.dto.RoomListItemResponse;
import com.KimZo2.Back.domain.room.dto.RoomPageResponse;
import com.KimZo2.Back.global.entity.Member;
import com.KimZo2.Back.global.exception.CustomException;
import com.KimZo2.Back.global.exception.ErrorCode;
import com.KimZo2.Back.global.entity.Room;
import com.KimZo2.Back.domain.room.repository.RoomRepository;
import com.KimZo2.Back.domain.room.repository.RoomListRepository;
import com.KimZo2.Back.domain.room.repository.RoomStoreRepository;
import com.KimZo2.Back.global.util.KeyFactory;
import lombok.RequiredArgsConstructor;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.security.crypto.password.PasswordEncoder;
import org.springframework.stereotype.Service;
import org.springframework.transaction.support.TransactionTemplate;

import java.util.*;

@Service
@RequiredArgsConstructor
public class RoomService {

    private static final Logger log = LoggerFactory.getLogger(RoomService.class);

    private final MemberRepository memberRepository;
    private final PasswordEncoder passwordEncoder;
    private final RoomRepository roomRepository;
    private final RoomStoreRepository roomStoreRepository;
    private final RoomListRepository roomListRepository;
    private final GuestRoom guestRoom;
    private final TransactionTemplate transactions;

    public RoomCreated createRoom(RoomCreateDTO dto, UUID memberId) {
        if (dto.getName() == null || dto.getName().isBlank() || dto.getName().length() > 255
                || dto.getRoomTime() <= 0 || dto.getMaxParticipants() <= 0) {
            throw new CustomException(ErrorCode.INVALID_INPUT_VALUE);
        }
        if (dto.isPrivate() && (dto.getPassword() == null || dto.getPassword().isBlank())) {
            throw new CustomException(ErrorCode.PASSWORD_REQUIRED_FOR_PRIVATE_ROOM);
        }
        Member creator = memberRepository.findById(memberId)
                .orElseThrow(() -> new CustomException(ErrorCode.MEMBER_NOT_FOUND));
        Room room = Room.builder().name(dto.getName().trim()).creator(creator)
                .maxParticipants(dto.getMaxParticipants()).roomTime(dto.getRoomTime())
                .roomType(dto.getRoomType()).build();
        if (dto.isPrivate()) room.makePrivate(passwordEncoder.encode(dto.getPassword()));

        // Mint the UUID once. Only expose a committed room to STOMP and the public index.
        try {
            transactions.executeWithoutResult(tx -> {
                roomRepository.saveAndFlush(room);
                roomStoreRepository.reserveName(room);
            });
        } catch (CustomException e) {
            throw e; // A competing reservation belongs to another room.
        } catch (RuntimeException e) {
            if (room.getId() != null) discardRuntime(room);
            log.error("Room transaction failed for {}", room.getId(), e);
            throw new CustomException(ErrorCode.ROOM_CREATION_FAILED);
        }

        try {
            roomStoreRepository.publish(room);
            return new RoomCreated(room.getId());
        } catch (RuntimeException e) {
            // The original transaction is over. Compensate independently even if Redis is unavailable.
            discardRuntime(room);
            roomRepository.deleteById(room.getId());
            log.error("Failed to publish room {}", room.getId(), e);
            throw new CustomException(ErrorCode.ROOM_CREATION_FAILED);
        }
    }

    private void discardRuntime(Room room) {
        try {
            roomStoreRepository.discard(room);
        } catch (RuntimeException ex) {
            log.error("Room cleanup failed for {}", room.getId(), ex);
        }
    }

    public RoomPageResponse guestRoom(int size) {
        UUID id = guestRoom.getId();
        if (id != null) {
            String key = id.toString();
            Map<String, String> hash = roomListRepository.findRoomsAsHashes(List.of(key)).getFirst();
            if (KeyFactory.VALUE_PUBLIC.equals(hash.get(KeyFactory.FIELD_VISIBILITY))
                    && KeyFactory.FIELD_TRUE.equals(hash.get(KeyFactory.FIELD_ACTIVE))) {
                return new RoomPageResponse(1, size, 1, false, List.of(toItem(key, hash)));
            }
        }
        return new RoomPageResponse(1, size, 0, false, List.of());
    }

    private static RoomListItemResponse toItem(String id, Map<String, String> h) {
        return new RoomListItemResponse(id, h.getOrDefault("roomName", ""),
                toInt(h.get("roomCurrentPersonCnt"), 0), toInt(h.get("roomMaximumPersonCnt"), 0),
                toInt(h.get("roomBackgroundImg"), 1));
    }

    // 방 조회
    public RoomPageResponse searchRoom(int page, int size){

        // page와 size 정규화
        int p = Math.max(page, 1);
        int s = Math.min(Math.max(size, 1), 6); // 오류 방지를 위해 최대 6개로만

        // 전체 public 인덱스 개수
        long total = roomListRepository.countPublic();
        // 만약 public 방이 0개라면 list 0개 return
        if (total == 0) {
            return new RoomPageResponse(1, s, 0, false, List.of());
        }

        // 만약 total 페이지가 요청한 페이지 수보다 적다면
        int totalPages = (int) Math.ceil((double) total / s);
        if (p > totalPages) p = totalPages; // 마지막 페이지로

        // 생성 최신순으로 roomId 추출
        long offset = (long) (p - 1) * s;
        // Pagination Hole의 문제 해결을 위해 1.5배의 리스트 가져오기
        List<String> ids = roomListRepository.findPublicIdsDesc(offset, (int)(s * 1.5));

        // 파이프라인으로 Hash 일괄 로드 -> redis와의 RTT 줄이기
        List<Map<String, String>> hashes = roomListRepository.findRoomsAsHashes(ids);

        List<RoomListItemResponse> items = new ArrayList<>(ids.size());
        List<String> prune = new ArrayList<>();

        // int totalElement = ids.size();

        for (int i = 0; i < ids.size(); i++) {
            String id = ids.get(i);
            Map<String, String> h = hashes.get(i);

            if (h == null || h.isEmpty()) {
                prune.add(id);
                log.warn("Found ghost room (ZSet exists but Hash missing) - ID: {}", id);
                continue;
            }

            // 비즈니스 규칙
            String visibility = h.getOrDefault(KeyFactory.FIELD_VISIBILITY, KeyFactory.VALUE_PUBLIC); // 0=PUBLIC, 1=PRIVATE
            String active = h.getOrDefault(KeyFactory.FIELD_ACTIVE, KeyFactory.FIELD_TRUE);
            if (!KeyFactory.VALUE_PUBLIC.equals(visibility) || !KeyFactory.FIELD_TRUE.equalsIgnoreCase(active)) {
                prune.add(id);
                log.debug("Filtering room - ID: {}, Visibility: {}, Active: {}", id, visibility, active);
                continue; }

            // DTO 매핑
            items.add(toItem(id, h));
        }

        if (items.size() > s) {
            items = items.subList(0, s);
        }

        // 정합성 보수 -> redis HASH에는 사라졋지만 zset인덱스에는 남아있음
        if (!prune.isEmpty()){
            log.info("Self-healing triggered: Removing {} invalid IDs from ZSet. IDs: {}", prune.size(), prune);
            roomListRepository.removeFromPublicIndex(prune);
        }

        boolean hasNext = p < totalPages;
        return new RoomPageResponse(p, s, items.size(), hasNext, items);
    }

    private static int toInt(String s, int def) {
        try { return (s == null) ? def : Integer.parseInt(s); }
        catch (NumberFormatException e) { return def; }
    }
}
