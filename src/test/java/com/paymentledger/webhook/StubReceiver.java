package com.paymentledger.webhook;

import java.io.IOException;
import java.net.InetAddress;
import java.net.InetSocketAddress;
import java.nio.charset.StandardCharsets;
import java.util.List;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.Executors;

import com.sun.net.httpserver.HttpServer;

/** A real HTTP server standing in for the receiver of webhooks. */
class StubReceiver {

    record Delivery(String eventId, String signature, byte[] rawBody) {

        String body() {
            return new String(rawBody, StandardCharsets.UTF_8);
        }
    }

    final List<Delivery> deliveries = new CopyOnWriteArrayList<>();
    volatile int status = 200;
    volatile long delayMillis = 0;

    private final HttpServer server;

    StubReceiver() {
        try {
            server = HttpServer.create(new InetSocketAddress(InetAddress.getLoopbackAddress(), 0), 0);
        } catch (IOException e) {
            throw new IllegalStateException(e);
        }
        server.setExecutor(Executors.newCachedThreadPool(runnable -> {
            Thread thread = new Thread(runnable);
            thread.setDaemon(true);
            return thread;
        }));
        server.createContext("/hooks", exchange -> {
            deliveries.add(new Delivery(
                    exchange.getRequestHeaders().getFirst("Webhook-Event-Id"),
                    exchange.getRequestHeaders().getFirst("Webhook-Signature"),
                    exchange.getRequestBody().readAllBytes()));
            try {
                Thread.sleep(delayMillis);
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
            }
            exchange.sendResponseHeaders(status, -1);
            exchange.close();
        });
        server.start();
    }

    String url() {
        return "http://localhost:" + server.getAddress().getPort() + "/hooks";
    }

    void reset() {
        deliveries.clear();
        status = 200;
        delayMillis = 0;
    }
}
