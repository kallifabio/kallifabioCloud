package com.example.hello;

import de.kallifabio.cloud.commands.BaseCloudCommand;
import de.kallifabio.cloud.module.CloudModule;

import java.util.Map;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;

/**
 * Minimales Beispielmodul. Zeigt alle vier Erweiterungspunkte:
 * Konsolenbefehl, REST-Route, Cloud-Event-Listener und wiederkehrende Aufgabe.
 * Jede Capability, die hier benutzt wird, muss in module.json deklariert sein.
 */
public class HelloModule extends CloudModule {

    private final AtomicInteger crashes = new AtomicInteger();

    @Override
    public void onEnable() {
        context().registerCommand("hello", new BaseCloudCommand() {
            @Override
            public boolean execute(String sender, String[] args) {
                info("Hallo von " + context().getName() + "! Abstuerze seit Start: " + crashes.get());
                return true;
            }

            @Override
            public String getDescription() {
                return "Beispielbefehl des HelloModule";
            }

            @Override
            public String getUsage() {
                return "hello";
            }
        });

        // GET /api/v1/modules/HelloModule/stats
        context().registerRoute("stats", request -> Map.of(
                "crashesSinceStart", crashes.get(),
                "runningServers", context().getMaster().getRunningServers().size()));

        // Auf Cloud-Events reagieren
        context().onEvent(event -> {
            if ("SERVER_QUARANTINED".equals(event.type()) || "GROUP_CRASH_LOOP_PAUSED".equals(event.type())) {
                crashes.incrementAndGet();
                context().warn("Event: " + event.type() + " - " + event.message());
            }
        });

        // Alle 5 Minuten etwas tun
        context().schedule(() -> context().info("laeuft, Server: " + context().getMaster().getRunningServers().size()),
                5, 300, TimeUnit.SECONDS);
    }
}
