package com.KimZo2.Back;

import com.KimZo2.Back.domain.roomparticipation.RoomPrincipal;
import com.KimZo2.Back.global.config.SocketRegistry;
import org.junit.jupiter.api.Test;
import org.springframework.dao.DataAccessResourceFailureException;
import org.springframework.web.socket.CloseStatus;
import org.springframework.web.socket.WebSocketHandler;
import org.springframework.web.socket.WebSocketSession;

import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.*;

class SocketRegistryTest {
    @Test
    void failedDeadlineLookupClosesOnlyThatSocketAndDoesNotAbortExpiryOrKeepLateConnects() throws Exception {
        var registry = new SocketRegistry();
        var transport = registry.decorate(mock(WebSocketHandler.class));
        var unavailable = mock(RoomPrincipal.class);
        when(unavailable.expired()).thenThrow(new DataAccessResourceFailureException("unavailable"));
        var expired = mock(RoomPrincipal.class);
        when(expired.expired()).thenReturn(true);
        var active = mock(RoomPrincipal.class);
        var failed = open(transport, "failed");
        var finished = open(transport, "finished");
        var valid = open(transport, "valid");
        registry.authenticated("failed", unavailable);
        registry.authenticated("finished", expired);
        registry.authenticated("valid", active);
        registry.expireSessions();
        verify(failed).close(any(CloseStatus.class));
        verify(finished).close(any(CloseStatus.class));
        verify(valid, never()).close(any(CloseStatus.class));
        verify(active).expired();

        transport.afterConnectionClosed(failed, CloseStatus.NORMAL);
        var late = mock(RoomPrincipal.class);
        registry.authenticated("failed", late);
        registry.expireSessions();
        verifyNoInteractions(late);
        verify(unavailable, times(1)).expired();
    }

    private WebSocketSession open(WebSocketHandler handler, String id) throws Exception {
        var socket = mock(WebSocketSession.class);
        when(socket.getId()).thenReturn(id);
        when(socket.isOpen()).thenReturn(true);
        handler.afterConnectionEstablished(socket);
        return socket;
    }
}
