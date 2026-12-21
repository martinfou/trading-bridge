package com.martinfou.trading.broker;

import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

import java.lang.reflect.InvocationHandler;
import java.lang.reflect.Method;
import java.lang.reflect.Proxy;
import java.util.ArrayList;
import java.util.Collections;
import java.util.List;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.ScheduledFuture;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;

import static org.junit.jupiter.api.Assertions.*;

@DisplayName("IbkrGatewaySupervisor Unit Tests (Story 46.1)")
class IbkrGatewaySupervisorTest {

    @Test
    @DisplayName("Should successfully connect, reconcile, and track heartbeat ack")
    void testConnectAndReconcile() {
        AtomicBoolean connected = new AtomicBoolean(false);
        AtomicInteger reconcileCount = new AtomicInteger(0);

        IbkrGatewaySupervisor supervisor = new IbkrGatewaySupervisor(
            () -> connected.set(true),
            () -> connected.set(false),
            reconcileCount::incrementAndGet,
            connected::get
        );

        supervisor.start();

        assertTrue(supervisor.isConnected());
        assertEquals(1, reconcileCount.get());
        assertNotNull(supervisor.lastHeartbeatAck());

        supervisor.stop();
        assertFalse(supervisor.isConnected());
        supervisor.close();
    }

    @Test
    @DisplayName("Should trigger state listeners on transition")
    void testStateListeners() {
        AtomicBoolean connected = new AtomicBoolean(false);
        AtomicInteger connectEvents = new AtomicInteger(0);

        IbkrGatewaySupervisor supervisor = new IbkrGatewaySupervisor(
            () -> connected.set(true),
            () -> connected.set(false),
            () -> {},
            connected::get
        );

        supervisor.addStateListener(state -> {
            if ("CONNECTED".equals(state)) {
                connectEvents.incrementAndGet();
            }
        });

        supervisor.start();
        assertEquals(1, connectEvents.get());
        supervisor.close();
    }

    @Test
    @DisplayName("Une panne ne doit pas empiler les chaînes de reconnexion (163 GB de log en 35 h, 20-21 déc 2026)")
    void reconnectChainsMustNotMultiply() {
        ManualScheduler scheduler = new ManualScheduler();
        AtomicInteger connectAttempts = new AtomicInteger(0);

        IbkrGatewaySupervisor supervisor = new IbkrGatewaySupervisor(
            () -> {
                connectAttempts.incrementAndGet();
                throw new IllegalStateException("502: Couldn't connect to TWS");
            },
            () -> {},
            () -> {},
            () -> false,
            scheduler.asExecutor()
        );

        supervisor.start();  // 1re tentative échoue -> 1 chaîne planifiée
        assertEquals(1, scheduler.reconnectTasks.size());

        // 60 heartbeats = 30 min de panne : avant le correctif, chacun empilait une chaîne
        // de plus, et chaque chaîne re-tentait toutes les 60 s (des dizaines de tentatives/s).
        for (int i = 0; i < 60; i++) {
            scheduler.runHeartbeat();
        }
        assertEquals(1, scheduler.totalScheduled(),
            "les heartbeats ne doivent pas empiler de nouvelles chaînes de reconnexion");

        // La chaîne unique se replanifie : une seule tentative ajoutée par échec.
        scheduler.runNextReconnect();
        assertEquals(2, scheduler.totalScheduled());
        assertEquals(2, connectAttempts.get());

        supervisor.close();
    }

    /**
     * Ordonnanceur manuel : {@code schedule} et {@code scheduleAtFixedRate} n'ouvrent aucune
     * thread, ils empilent les tâches pour que le test les exécute à la demande.
     */
    private static final class ManualScheduler implements InvocationHandler {
        final List<Runnable> reconnectTasks = new ArrayList<>();
        final List<Runnable> heartbeats = new ArrayList<>();
        private int scheduled;

        int totalScheduled() {
            return scheduled;
        }

        ScheduledExecutorService asExecutor() {
            return (ScheduledExecutorService) Proxy.newProxyInstance(
                IbkrGatewaySupervisorTest.class.getClassLoader(),
                new Class<?>[]{ScheduledExecutorService.class}, this);
        }

        void runHeartbeat() {
            heartbeats.forEach(Runnable::run);
        }

        void runNextReconnect() {
            reconnectTasks.remove(0).run();
        }

        @Override
        public Object invoke(Object proxy, Method method, Object[] args) {
            switch (method.getName()) {
                case "schedule":
                    reconnectTasks.add((Runnable) args[0]);
                    scheduled++;
                    return future();
                case "scheduleAtFixedRate":
                    heartbeats.add((Runnable) args[0]);
                    return future();
                case "shutdownNow":
                    return Collections.emptyList();
                case "isShutdown":
                    return false;
                default:
                    throw new UnsupportedOperationException("ManualScheduler: " + method.getName());
            }
        }

        private ScheduledFuture<?> future() {
            return (ScheduledFuture<?>) Proxy.newProxyInstance(
                IbkrGatewaySupervisorTest.class.getClassLoader(),
                new Class<?>[]{ScheduledFuture.class},
                (p, m, a) -> {
                    switch (m.getName()) {
                        case "isDone":
                        case "isCancelled":
                            return false;
                        case "cancel":
                            return true;
                        default:
                            return null;
                    }
                });
        }
    }
}
