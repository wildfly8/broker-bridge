package io.github.wildfly8.brokerbridge;

import java.io.IOException;
import java.io.OutputStream;
import java.net.InetSocketAddress;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.util.List;
import java.util.Map;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import com.fasterxml.jackson.core.JacksonException;
import com.sun.net.httpserver.HttpExchange;
import com.sun.net.httpserver.HttpServer;

import io.github.wildfly8.brokerbridge.Model.HistoryRequest;
import io.github.wildfly8.brokerbridge.Model.OrderAccepted;
import io.github.wildfly8.brokerbridge.Model.OrderRequest;
import io.github.wildfly8.brokerbridge.Model.ResolveRequest;
import io.github.wildfly8.brokerbridge.Model.SnapshotRequest;
import io.github.wildfly8.brokerbridge.Model.SubscriptionId;
import io.github.wildfly8.brokerbridge.Model.SubscriptionRequest;

/** Bridge API v1 over the JDK HTTP server; every request runs on its own virtual thread. */
final class BridgeHttpServer {

	private static final Logger log = LoggerFactory.getLogger(BridgeHttpServer.class);

	/** Whether the most recent request ran on a virtual thread (checked by tests). */
	static volatile boolean lastHandlerVirtual;

	private final BrokerService broker;
	private final EventHub hub;
	private final long heartbeatMs;
	private final ExecutorService executor = Executors.newVirtualThreadPerTaskExecutor();
	private final HttpServer server;
	/** The bearer token the order routes need, or null for none. */
	private final byte[] orderToken;

	interface Handler {
		void handle(HttpExchange ex) throws IOException;
	}

	BridgeHttpServer(String bind, int port, BrokerService broker, EventHub hub, long heartbeatMs) throws IOException {
		this(bind, port, broker, hub, heartbeatMs, null);
	}

	BridgeHttpServer(String bind, int port, BrokerService broker, EventHub hub, long heartbeatMs, String orderToken) throws IOException {
		this.orderToken = orderToken == null ? null : orderToken.getBytes(StandardCharsets.UTF_8);
		this.broker = broker;
		this.hub = hub;
		this.heartbeatMs = heartbeatMs;
		this.server = HttpServer.create(new InetSocketAddress(bind, port), 0);
		server.setExecutor(executor);
		route("/v1/status", this::status);
		route("/v1/account", this::account);
		route("/v1/subscriptions", this::subscriptions);
		route("/v1/snapshots", this::snapshots);
		route("/v1/history", this::history);
		route("/v1/contracts/resolve", this::resolve);
		route("/v1/orders", this::orders);
		route("/v1/events", this::events);
	}

	void start() {
		server.start();
		log.info("Bridge API listening on {}", server.getAddress());
	}

	void stop() {
		server.stop(0);
		executor.shutdownNow();
	}

	int port() {
		return server.getAddress().getPort();
	}

	private void route(String path, Handler h) {
		server.createContext(path, ex -> {
			lastHandlerVirtual = Thread.currentThread().isVirtual();
			try {
				h.handle(ex);
			} catch (ApiException e) {
				if (e.retryAfterSeconds() != null) {
					ex.getResponseHeaders().set("Retry-After", Integer.toString(e.retryAfterSeconds()));
				}
				reply(ex, e.status(), e.retryable() ? Map.of("error", e.getMessage(), "retryable", true)
						: Map.of("error", e.getMessage()));
			} catch (JacksonException e) {
				reply(ex, 400, Map.of("error", "malformed request: " + e.getOriginalMessage()));
			} catch (NumberFormatException e) {
				reply(ex, 400, Map.of("error", "malformed id: " + e.getMessage()));
			} catch (IOException e) {
				log.debug("Client went away: {}", e.toString());
			} catch (RuntimeException e) {
				log.error("Request {} {} failed", ex.getRequestMethod(), ex.getRequestURI(), e);
				reply(ex, 500, Map.of("error", "internal error"));
			} finally {
				ex.close();
			}
		});
	}

	private void status(HttpExchange ex) throws IOException {
		expect(ex, "GET", "/v1/status");
		reply(ex, 200, broker.status());
	}

	/** The account the session manages, as the broker reports it: a read of what the bridge already holds, so it needs no order token. */
	private void account(HttpExchange ex) throws IOException {
		expect(ex, "GET", "/v1/account");
		// the account is private: nothing between the caller and the bridge keeps a copy
		ex.getResponseHeaders().set("Cache-Control", "no-store");
		reply(ex, 200, broker.account());
	}

	private void subscriptions(HttpExchange ex) throws IOException {
		String id = tail(ex, "/v1/subscriptions");
		if (id == null && "GET".equals(ex.getRequestMethod())) {
			// the streams the bridge holds and the clients attached to its event stream: needs neither the broker nor a token
			reply(ex, 200, new Model.SubscriptionList(broker.subscriptions(), hub.clientCount()));
		} else if (id == null) {
			expect(ex, "POST", "/v1/subscriptions");
			int subscriptionId = broker.subscribe(read(ex, SubscriptionRequest.class));
			reply(ex, 200, new SubscriptionId(subscriptionId));
		} else {
			expect(ex, "DELETE", ex.getRequestURI().getPath());
			broker.unsubscribe(Integer.parseInt(id));
			reply(ex, 204, null);
		}
	}

	private void snapshots(HttpExchange ex) throws IOException {
		expect(ex, "POST", "/v1/snapshots");
		reply(ex, 200, broker.snapshot(read(ex, SnapshotRequest.class)));
	}

	private void history(HttpExchange ex) throws IOException {
		expect(ex, "POST", "/v1/history");
		reply(ex, 200, broker.history(read(ex, HistoryRequest.class)));
	}

	private void resolve(HttpExchange ex) throws IOException {
		expect(ex, "POST", "/v1/contracts/resolve");
		reply(ex, 200, broker.resolve(read(ex, ResolveRequest.class).instrument()));
	}

	/**
	 * The order routes place and cancel orders, which the rest of the API does not: whatever shares the bridge's network namespace
	 * (the web server, the batch, anything that gets into them) can reach every route, so these need a token that only the client
	 * that places orders knows when one is configured. The check comes before the method, the body and the broker.
	 */
	private void requireOrderToken(HttpExchange ex) {
		if (orderToken == null) {
			return;
		}
		String header = ex.getRequestHeaders().getFirst("Authorization");
		// the scheme is not case-sensitive (RFC 7235); the token is compared in constant time
		byte[] given = header != null && header.regionMatches(true, 0, "Bearer ", 0, 7)
				? header.substring(7).trim().getBytes(StandardCharsets.UTF_8) : null;
		if (given == null || !MessageDigest.isEqual(orderToken, given)) {
			ex.getResponseHeaders().set("WWW-Authenticate", "Bearer");
			throw new ApiException(401, "the order routes need the bearer token (BRIDGE_ORDER_TOKEN): nothing was sent to the broker");
		}
	}

	private void orders(HttpExchange ex) throws IOException {
		requireOrderToken(ex);
		String id = tail(ex, "/v1/orders");
		if (id == null) {
			expect(ex, "POST", "/v1/orders");
			reply(ex, 202, new OrderAccepted(broker.placeOrder(read(ex, OrderRequest.class))));
		} else {
			expect(ex, "DELETE", ex.getRequestURI().getPath());
			long clientOrderId = Long.parseLong(id);
			broker.cancelOrder(clientOrderId);
			reply(ex, 202, new OrderAccepted(clientOrderId));
		}
	}

	private void events(HttpExchange ex) throws IOException {
		expect(ex, "GET", "/v1/events");
		ex.getResponseHeaders().set("Content-Type", "text/event-stream; charset=utf-8");
		ex.getResponseHeaders().set("Cache-Control", "no-cache");
		Long after = lastEventId(ex);
		ex.sendResponseHeaders(200, 0);
		// register before reading the replay so nothing published in between is missed
		EventHub.Client client = hub.register();
		EventLog eventLog = hub.eventLog();
		long replayedUpTo = 0;
		try (OutputStream out = ex.getResponseBody()) {
			write(out, EventHub.frame(0, "connection", Json.write(broker.status())));
			if (after != null) {
				if (eventLog.truncatedAfter(after)) {
					log.warn("Client asked to replay after {}, older than kept events (oldest {})", after, eventLog.oldestKept());
					write(out, EventHub.frame(0, "replay-truncated",
							Json.write(Map.of("after", after, "oldestKept", eventLog.oldestKept()))));
				}
				List<EventLog.Entry> replay = eventLog.after(after);
				for (EventLog.Entry e : replay) {
					write(out, EventHub.frame(e.id(), e.event(), e.json()));
					replayedUpTo = e.id();
				}
				write(out, EventHub.frame(0, "replay-complete",
						Json.write(Map.of("replayed", replay.size(), "after", after))));
				log.info("Event-stream client resumed after {}: replayed {} order events", after, replay.size());
			} else {
				write(out, EventHub.frame(0, "replay-complete", Json.write(Map.of("replayed", 0))));
			}
			log.info("Event-stream client connected ({} total)", hub.clientCount());
			EventHub.Frame frame;
			while ((frame = hub.next(client, heartbeatMs)) != null) {
				if (EventHub.alreadyReplayed(frame, replayedUpTo)) {
					continue; // an order event the replay has just sent
				}
				write(out, frame.text());
			}
		} catch (InterruptedException e) {
			Thread.currentThread().interrupt();
		} finally {
			hub.unregister(client);
			log.info("Event-stream client disconnected ({} left)", hub.clientCount());
		}
	}

	private static void write(OutputStream out, String frame) throws IOException {
		out.write(frame.getBytes(StandardCharsets.UTF_8));
		out.flush();
	}

	/** {@code Last-Event-ID} header, else {@code ?lastEventId=}; null when absent. */
	private static Long lastEventId(HttpExchange ex) {
		String v = ex.getRequestHeaders().getFirst("Last-Event-ID");
		String q = ex.getRequestURI().getRawQuery();
		if ((v == null || v.isBlank()) && q != null) {
			for (String part : q.split("&")) {
				if (part.startsWith("lastEventId=")) {
					v = part.substring("lastEventId=".length());
				}
			}
		}
		if (v == null || v.isBlank()) {
			return null;
		}
		try {
			return Long.parseLong(v.trim());
		} catch (NumberFormatException e) {
			throw new ApiException(400, "Last-Event-ID is not an event id: " + v);
		}
	}

	/** The path segment after {@code base}, or null when the path is exactly {@code base}. */
	private static String tail(HttpExchange ex, String base) {
		String path = ex.getRequestURI().getPath();
		if (path.equals(base) || path.equals(base + "/")) {
			return null;
		}
		String rest = path.substring(base.length() + 1);
		if (rest.isEmpty() || rest.contains("/")) {
			throw new ApiException(404, "not found: " + path);
		}
		return rest;
	}

	private static void expect(HttpExchange ex, String method, String path) {
		if (!ex.getRequestURI().getPath().equals(path)) {
			throw new ApiException(404, "not found: " + ex.getRequestURI().getPath());
		}
		if (!ex.getRequestMethod().equals(method)) {
			ex.getResponseHeaders().set("Allow", method);
			throw new ApiException(405, "method not allowed");
		}
	}

	private static <T> T read(HttpExchange ex, Class<T> type) throws IOException {
		T value = Json.MAPPER.readValue(ex.getRequestBody(), type);
		if (value == null) {
			throw new ApiException(400, "request body is required");
		}
		return value;
	}

	private static void reply(HttpExchange ex, int status, Object body) throws IOException {
		if (body == null) {
			ex.sendResponseHeaders(status, -1);
			return;
		}
		byte[] bytes = Json.write(body).getBytes(StandardCharsets.UTF_8);
		ex.getResponseHeaders().set("Content-Type", "application/json");
		ex.sendResponseHeaders(status, bytes.length);
		try (OutputStream out = ex.getResponseBody()) {
			out.write(bytes);
		}
	}
}
