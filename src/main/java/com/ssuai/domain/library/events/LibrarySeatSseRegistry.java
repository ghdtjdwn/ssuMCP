package com.ssuai.domain.library.events;

import com.ssuai.domain.library.dto.LibraryFloor;
import com.ssuai.global.exception.ApiException;
import com.ssuai.global.exception.ErrorCode;

import java.io.IOException;
import java.util.List;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.CopyOnWriteArrayList;
import jakarta.annotation.PostConstruct;
import jakarta.annotation.PreDestroy;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Component;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.web.servlet.mvc.method.annotation.SseEmitter;

@Component
public class LibrarySeatSseRegistry {

    private static final Logger log = LoggerFactory.getLogger(LibrarySeatSseRegistry.class);
    private static final long TIMEOUT_MS = 55_000L; // 55s — stays under Vercel rewrite 120s hard cut
    private static final String HEARTBEAT_COMMENT = "heartbeat";
    /**
     * Open streams one process holds at most. The home page opens one per floor for every visitor, so
     * a launch-day crowd is thousands of long-lived connections on a 600 MB heap. Past the cap a new
     * stream is refused; the page still shows seats and refreshes them on its own timer.
     */
    static final int DEFAULT_MAX_STREAMS = 2000;

    private final LibrarySeatEventBus eventBus;
    private final Map<Integer, List<SseEmitter>> floorEmitters = new ConcurrentHashMap<>();
    private final int maxStreams;
    private LibrarySeatEventBus.Subscription subscription;

    public LibrarySeatSseRegistry(LibrarySeatEventBus eventBus) {
        this(eventBus, DEFAULT_MAX_STREAMS);
    }

    @Autowired
    public LibrarySeatSseRegistry(LibrarySeatEventBus eventBus,
            @Value("${ssuai.library.seat-events.max-streams:" + DEFAULT_MAX_STREAMS + "}") int maxStreams) {
        this.eventBus = eventBus;
        this.maxStreams = maxStreams;
    }

    @PostConstruct
    public void init() {
        this.subscription = eventBus.subscribe(this::onSeatEvent);
        log.info("LibrarySeatSseRegistry initialized and subscribed to seat events");
    }

    @PreDestroy
    public void destroy() {
        if (subscription != null) {
            subscription.close();
        }
        floorEmitters.values().forEach(list -> list.forEach(emitter -> {
            try {
                emitter.complete();
            } catch (Exception ex) {
                // Ignore failure during cleanup
            }
        }));
        floorEmitters.clear();
        log.info("LibrarySeatSseRegistry destroyed");
    }

    public SseEmitter createEmitter(int floorCode) {
        // A count a few over the cap under a race is fine; the cap only keeps memory bounded.
        if (floorEmitters.values().stream().mapToInt(List::size).sum() >= maxStreams) {
            throw new ApiException(ErrorCode.CONNECTOR_UNAVAILABLE, "실시간 좌석 알림 연결이 가득 찼습니다. 좌석 현황은 계속 볼 수 있습니다.");
        }
        SseEmitter emitter = new SseEmitter(TIMEOUT_MS);
        List<SseEmitter> emitters = floorEmitters.computeIfAbsent(floorCode, k -> new CopyOnWriteArrayList<>());
        emitters.add(emitter);

        emitter.onCompletion(() -> removeEmitter(floorCode, emitter));
        emitter.onTimeout(() -> removeEmitter(floorCode, emitter));
        emitter.onError(ex -> removeEmitter(floorCode, emitter));

        try {
            emitter.send(SseEmitter.event().name("connect").data("connected"));
        } catch (IOException e) {
            removeEmitter(floorCode, emitter);
        }

        return emitter;
    }

    @Scheduled(fixedDelay = 20_000)
    public void sendHeartbeats() {
        floorEmitters.forEach((floor, emitters) -> {
            List<SseEmitter> deadEmitters = new CopyOnWriteArrayList<>();
            for (SseEmitter emitter : emitters) {
                try {
                    emitter.send(SseEmitter.event().comment(HEARTBEAT_COMMENT));
                } catch (IOException | IllegalStateException ex) {
                    deadEmitters.add(emitter);
                }
            }
            if (!deadEmitters.isEmpty()) {
                emitters.removeAll(deadEmitters);
            }
        });
    }

    private void removeEmitter(int floorCode, SseEmitter emitter) {
        List<SseEmitter> emitters = floorEmitters.get(floorCode);
        if (emitters != null) {
            emitters.remove(emitter);
        }
    }

    private void onSeatEvent(LibrarySeatEvent event) {
        if (event.roomId() == null) {
            return;
        }

        int floorCode = getFloorCodeFromRoomId(event.roomId());
        if (floorCode == 0) {
            return;
        }

        List<SseEmitter> emitters = floorEmitters.get(floorCode);
        if (emitters == null || emitters.isEmpty()) {
            return;
        }

        List<SseEmitter> deadEmitters = new CopyOnWriteArrayList<>();
        for (SseEmitter emitter : emitters) {
            try {
                emitter.send(SseEmitter.event()
                        .name("seat-update")
                        .data(event));
            } catch (IOException | IllegalStateException ex) {
                deadEmitters.add(emitter);
            }
        }

        if (!deadEmitters.isEmpty()) {
            emitters.removeAll(deadEmitters);
        }
    }

    private int getFloorCodeFromRoomId(int roomId) {
        return LibraryFloor.ofRoomId(roomId).map(LibraryFloor::code).orElse(0);
    }

    // Package-private method for testing
    Map<Integer, List<SseEmitter>> getFloorEmitters() {
        return floorEmitters;
    }
}
