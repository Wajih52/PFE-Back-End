package tn.weeding.agenceevenementielle.services;

import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.messaging.simp.SimpMessagingTemplate;
import org.springframework.stereotype.Service;
import tn.weeding.agenceevenementielle.dto.websocket.SyncEventDto;

import java.time.LocalDateTime;

@Service
@RequiredArgsConstructor
@Slf4j
public class RealtimeSyncService {

    private final SimpMessagingTemplate messagingTemplate;
    private static final String TOPIC_UPDATES = "/topic/updates";

    public void notifyUpdate(String module, String action, Long entityId, String message) {
        SyncEventDto event = SyncEventDto.builder()
                .module(module)
                .action(action)
                .entityId(entityId)
                .message(message)
                .timestamp(LocalDateTime.now())
                .build();

        messagingTemplate.convertAndSend(TOPIC_UPDATES, event);
        log.debug("Événement WebSocket envoyé : [{}] {} (id={})", module, action, entityId);
    }
}