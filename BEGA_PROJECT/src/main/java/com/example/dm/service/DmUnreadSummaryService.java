package com.example.dm.service;

import com.example.dm.dto.DmRoomDto;
import com.example.dm.dto.DmUnreadSummaryDto;
import java.time.Instant;
import java.util.Comparator;
import java.util.List;
import lombok.RequiredArgsConstructor;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

@Service
@RequiredArgsConstructor
@Transactional(readOnly = true)
public class DmUnreadSummaryService {

    static final int MAX_PREVIEW_LENGTH = 80;

    private final DmRoomService dmRoomService;

    public DmUnreadSummaryDto getUnreadSummary(Long currentUserId) {
        List<DmRoomDto.InboxItem> rooms = dmRoomService.getMyRooms(currentUserId);
        if (rooms == null || rooms.isEmpty()) {
            return new DmUnreadSummaryDto(0, 0, null, null, null, null);
        }

        List<DmRoomDto.InboxItem> unreadRooms = rooms.stream()
                .filter(DmRoomDto.InboxItem::isHasUnread)
                .toList();

        if (unreadRooms.isEmpty()) {
            return new DmUnreadSummaryDto(0, rooms.size(), null, null, null, null);
        }

        DmRoomDto.InboxItem latest = unreadRooms.stream()
                .max(Comparator.comparing(
                        this::extractLastMessageAt,
                        Comparator.nullsFirst(Instant::compareTo)))
                .orElse(unreadRooms.get(0));

        DmRoomDto.TargetUser target = latest.getTargetUser();
        String rawPreview = latest.getLastMessage() != null
                ? latest.getLastMessage().getContent()
                : null;

        return new DmUnreadSummaryDto(
                unreadRooms.size(),
                rooms.size(),
                latest.getRoomId(),
                target != null ? target.getHandle() : null,
                target != null ? target.getName() : null,
                truncatePreview(rawPreview));
    }

    private Instant extractLastMessageAt(DmRoomDto.InboxItem item) {
        return item != null && item.getLastMessage() != null
                ? item.getLastMessage().getCreatedAt()
                : null;
    }

    private String truncatePreview(String content) {
        if (content == null) {
            return null;
        }
        String trimmed = content.trim();
        if (trimmed.length() <= MAX_PREVIEW_LENGTH) {
            return trimmed;
        }
        int end = MAX_PREVIEW_LENGTH - 1;
        if (Character.isHighSurrogate(trimmed.charAt(end - 1))) {
            end--;
        }
        return trimmed.substring(0, end) + "…";
    }
}
