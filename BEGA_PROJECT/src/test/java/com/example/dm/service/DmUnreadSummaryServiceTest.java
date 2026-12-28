package com.example.dm.service;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.Mockito.when;

import com.example.dm.dto.DmRoomDto;
import com.example.dm.dto.DmUnreadSummaryDto;
import java.time.Instant;
import java.util.List;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.mockito.InjectMocks;
import org.mockito.Mock;
import org.mockito.junit.jupiter.MockitoExtension;

@ExtendWith(MockitoExtension.class)
class DmUnreadSummaryServiceTest {

    @Mock
    private DmRoomService dmRoomService;

    @InjectMocks
    private DmUnreadSummaryService service;

    @Test
    @DisplayName("미읽음 대화방 수와 가장 최근 미읽음 대화방 요약을 반환한다")
    void countsUnreadRoomsAndExtractsLatestPreview() {
        DmRoomDto.InboxItem olderUnread = DmRoomDto.InboxItem.builder()
                .roomId(10L)
                .hasUnread(true)
                .targetUser(DmRoomDto.TargetUser.builder().id(2L).handle("fan1").name("팬1").build())
                .lastMessage(DmRoomDto.InboxItem.LastMessagePreview.builder()
                        .content("먼저 보낸 문의입니다.")
                        .createdAt(Instant.parse("2026-07-11T08:00:00Z"))
                        .senderId(2L)
                        .build())
                .build();

        DmRoomDto.InboxItem latestUnread = DmRoomDto.InboxItem.builder()
                .roomId(20L)
                .hasUnread(true)
                .targetUser(DmRoomDto.TargetUser.builder().id(3L).handle("host_kim").name("김호스트").build())
                .lastMessage(DmRoomDto.InboxItem.LastMessagePreview.builder()
                        .content("1루 게이트 앞에서 6시에 봬요!")
                        .createdAt(Instant.parse("2026-07-11T09:30:00Z"))
                        .senderId(3L)
                        .build())
                .build();

        DmRoomDto.InboxItem readRoom = DmRoomDto.InboxItem.builder()
                .roomId(30L)
                .hasUnread(false)
                .build();

        when(dmRoomService.getMyRooms(1L)).thenReturn(List.of(olderUnread, latestUnread, readRoom));

        DmUnreadSummaryDto summary = service.getUnreadSummary(1L);

        assertThat(summary.unreadRoomCount()).isEqualTo(2);
        assertThat(summary.totalRoomCount()).isEqualTo(3);
        assertThat(summary.latestUnreadRoomId()).isEqualTo(20L);
        assertThat(summary.latestUnreadHandle()).isEqualTo("host_kim");
        assertThat(summary.latestUnreadSenderName()).isEqualTo("김호스트");
        assertThat(summary.latestUnreadPreview()).isEqualTo("1루 게이트 앞에서 6시에 봬요!");
    }

    @Test
    @DisplayName("모든 대화방을 읽은 상태면 미읽음 건수 0과 null 요약을 반환한다")
    void returnsZeroWhenAllRoomsRead() {
        DmRoomDto.InboxItem readRoom = DmRoomDto.InboxItem.builder()
                .roomId(30L)
                .hasUnread(false)
                .build();
        when(dmRoomService.getMyRooms(1L)).thenReturn(List.of(readRoom));

        DmUnreadSummaryDto summary = service.getUnreadSummary(1L);

        assertThat(summary.unreadRoomCount()).isZero();
        assertThat(summary.totalRoomCount()).isEqualTo(1);
        assertThat(summary.latestUnreadRoomId()).isNull();
    }

    @Test
    @DisplayName("80자를 초과하는 미읽음 미리보기 메시지는 말줄임표로 절단한다")
    void truncatesLongPreview() {
        String longContent = "가".repeat(120);
        DmRoomDto.InboxItem unread = DmRoomDto.InboxItem.builder()
                .roomId(50L)
                .hasUnread(true)
                .targetUser(DmRoomDto.TargetUser.builder().id(9L).handle("long_sender").name("긴메시지").build())
                .lastMessage(DmRoomDto.InboxItem.LastMessagePreview.builder()
                        .content(longContent)
                        .createdAt(Instant.parse("2026-07-11T10:00:00Z"))
                        .senderId(9L)
                        .build())
                .build();
        when(dmRoomService.getMyRooms(1L)).thenReturn(List.of(unread));

        DmUnreadSummaryDto summary = service.getUnreadSummary(1L);

        assertThat(summary.latestUnreadPreview()).hasSize(DmUnreadSummaryService.MAX_PREVIEW_LENGTH);
        assertThat(summary.latestUnreadPreview()).endsWith("…");
    }

    @Test
    @DisplayName("절단 경계의 이모지는 반으로 자르지 않는다")
    void doesNotSplitSurrogatePairWhenTruncating() {
        String content = "a".repeat(DmUnreadSummaryService.MAX_PREVIEW_LENGTH - 2) + "🔥".repeat(5);
        DmRoomDto.InboxItem unread = DmRoomDto.InboxItem.builder()
                .roomId(60L)
                .hasUnread(true)
                .lastMessage(DmRoomDto.InboxItem.LastMessagePreview.builder()
                        .content(content)
                        .createdAt(Instant.parse("2026-07-11T10:00:00Z"))
                        .senderId(9L)
                        .build())
                .build();
        when(dmRoomService.getMyRooms(1L)).thenReturn(List.of(unread));

        DmUnreadSummaryDto summary = service.getUnreadSummary(1L);

        assertThat(summary.latestUnreadPreview())
                .isEqualTo("a".repeat(DmUnreadSummaryService.MAX_PREVIEW_LENGTH - 2) + "…");
    }
}
