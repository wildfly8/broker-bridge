package io.github.wildfly8.brokerbridge;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.io.BufferedReader;
import java.io.InputStream;
import java.io.InputStreamReader;
import java.math.BigDecimal;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.util.List;
import java.util.concurrent.TimeUnit;

import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import com.fasterxml.jackson.databind.JsonNode;
import com.ib.client.ContractDetails;
import com.ib.client.Decimal;
import com.ib.client.TickAttrib;

class BridgeHttpServerTest {

	private static final String SPY = "{\"symbol\":\"SPY\",\"type\":\"STOCK\",\"exchange\":\"SMART\",\"currency\":\"USD\"}";

	private final HttpClient http = HttpClient.newBuilder().connectTimeout(Duration.ofSeconds(5)).build();
	private BridgeState state;
	private FakeIbClient ib;
	private IbCallbacks callbacks;
	private EventHub hub;
	private BridgeHttpServer server;

	private void start(boolean ordersEnabled, boolean connected) throws Exception {
		start(ordersEnabled, connected, null);
	}

	private void start(boolean ordersEnabled, boolean connected, String orderToken) throws Exception {
		start(ordersEnabled, connected, orderToken, EventLog.inMemory(1000, System.currentTimeMillis()));
	}

	private void start(boolean ordersEnabled, boolean connected, String orderToken, EventLog eventLog) throws Exception {
		state = new BridgeState();
		hub = new EventHub(eventLog);
		ib = new FakeIbClient();
		ib.connected = connected;
		state.connected(connected, connected ? 222 : null);
		callbacks = new IbCallbacks(state, hub, ordersEnabled);
		BrokerService broker = new BrokerService(ib, state, ordersEnabled, hub.eventLog());
		server = new BridgeHttpServer("127.0.0.1", 0, broker, hub, 200, orderToken);
		server.start();
	}

	@AfterEach
	void stop() {
		if (server != null) {
			server.stop();
		}
	}

	private HttpResponse<String> send(String method, String path, String body) throws Exception {
		return send(method, path, body, null);
	}

	private HttpResponse<String> send(String method, String path, String body, String authorization) throws Exception {
		HttpRequest.Builder b = HttpRequest.newBuilder(URI.create("http://127.0.0.1:" + server.port() + path))
				.timeout(Duration.ofSeconds(10));
		if (authorization != null) {
			b.header("Authorization", authorization);
		}
		b.method(method, body == null ? HttpRequest.BodyPublishers.noBody() : HttpRequest.BodyPublishers.ofString(body));
		return http.send(b.build(), HttpResponse.BodyHandlers.ofString());
	}

	private static JsonNode json(HttpResponse<String> r) throws Exception {
		return Json.MAPPER.readTree(r.body());
	}

	@Test
	void statusRunsOnVirtualThread() throws Exception {
		start(false, true);
		state.accounts(Json.maskAccounts("DU1234567"));
		HttpResponse<String> r = send("GET", "/v1/status", null);
		assertEquals(200, r.statusCode());
		JsonNode s = json(r);
		assertTrue(s.get("connected").asBoolean());
		assertEquals(222, s.get("serverVersion").asInt());
		assertEquals("DU*****67", s.get("accounts").asText());
		assertFalse(s.get("ordersEnabled").asBoolean());
		assertTrue(BridgeHttpServer.lastHandlerVirtual, "handlers must run on virtual threads");
	}

	@Test
	void subscribeAndUnsubscribe() throws Exception {
		start(false, true);
		HttpResponse<String> r = send("POST", "/v1/subscriptions",
				"{\"instrument\":" + SPY + ",\"tag\":\"2\",\"genericTicks\":\"100,101,105\"}");
		assertEquals(200, r.statusCode(), r.body());
		int id = json(r).get("subscriptionId").asInt();
		assertTrue(ib.calls.contains("mktData " + id + " SPY [100,101,105] false"), ib.calls.toString());
		assertEquals(204, send("DELETE", "/v1/subscriptions/" + id, null).statusCode());
		assertTrue(ib.calls.contains("cancelMktData " + id));
		assertFalse(state.subscriptions.containsKey(id));
	}

	/** A client can tell its own streams from those an earlier run of it left: each stream is listed with the mark it was opened with. */
	@Test
	void theStreamsTheBridgeHoldsAreListedWithTheirOwnersAndTheNumberOfClientsOfTheEventStream() throws Exception {
		start(false, true);
		JsonNode empty = json(send("GET", "/v1/subscriptions", null));
		assertEquals(0, empty.get("subscriptions").size());
		assertEquals(0, empty.get("eventClients").asInt());
		int a = json(send("POST", "/v1/subscriptions", "{\"instrument\":" + SPY + ",\"tag\":\"2\",\"genericTicks\":\"100\",\"owner\":\"run-A\"}")).get("subscriptionId").asInt();
		int b = json(send("POST", "/v1/subscriptions", "{\"instrument\":" + SPY + ",\"tag\":\"3\"}")).get("subscriptionId").asInt();
		int c = json(send("POST", "/v1/subscriptions", "{\"instrument\":" + SPY + ",\"tag\":\"4\",\"snapshot\":true,\"owner\":\"run-B\"}")).get("subscriptionId").asInt();
		HttpResponse<String> r = send("GET", "/v1/subscriptions", null);
		assertEquals(200, r.statusCode(), r.body());
		assertEquals("application/json", r.headers().firstValue("Content-Type").orElse(null));
		JsonNode list = json(r).get("subscriptions");
		assertEquals(3, list.size());
		assertTrue(a < b && b < c);
		assertEquals(a, list.get(0).get("subscriptionId").asInt(), "by id");
		assertEquals("2", list.get(0).get("tag").asText());
		assertEquals("run-A", list.get(0).get("owner").asText());
		assertEquals("SPY", list.get(0).get("instrument").get("symbol").asText());
		assertFalse(list.get(0).get("snapshot").asBoolean());
		assertEquals("100", list.get(0).get("genericTicks").asText());
		assertEquals(b, list.get(1).get("subscriptionId").asInt());
		assertFalse(list.get(1).has("owner"), "a stream opened without a mark has none");
		assertFalse(list.get(1).has("genericTicks"));
		assertEquals(c, list.get(2).get("subscriptionId").asInt());
		assertEquals("run-B", list.get(2).get("owner").asText());
		assertTrue(list.get(2).get("snapshot").asBoolean());
		// the clients attached to the event stream are counted
		EventHub.Client attached = hub.register();
		EventHub.Client another = hub.register();
		assertEquals(2, json(send("GET", "/v1/subscriptions", null)).get("eventClients").asInt());
		hub.unregister(attached);
		hub.unregister(another);
		assertEquals(0, json(send("GET", "/v1/subscriptions", null)).get("eventClients").asInt());
		// a stream that is cancelled leaves the list
		assertEquals(204, send("DELETE", "/v1/subscriptions/" + a, null).statusCode());
		assertEquals(List.of(b, c), java.util.stream.StreamSupport.stream(json(send("GET", "/v1/subscriptions", null)).get("subscriptions").spliterator(), false)
				.map(n -> n.get("subscriptionId").asInt()).toList());
	}

	@Test
	void theListOfStreamsNeedsNeitherTheBrokerNorTheOrderTokenAndOtherMethodsAreRefused() throws Exception {
		start(true, false, "a-token-of-at-least-16-chars");
		HttpResponse<String> r = send("GET", "/v1/subscriptions", null);
		assertEquals(200, r.statusCode(), "not connected to the broker, a token configured for the orders: " + r.body());
		assertEquals(405, send("PUT", "/v1/subscriptions", "{}").statusCode());
		assertEquals(405, send("PATCH", "/v1/subscriptions", "{}").statusCode());
	}

	@Test
	void disconnectedIs503() throws Exception {
		start(true, false);
		HttpResponse<String> r = send("POST", "/v1/subscriptions", "{\"instrument\":" + SPY + "}");
		assertEquals(503, r.statusCode());
		assertTrue(json(r).get("retryable").asBoolean());
		assertEquals(503, send("POST", "/v1/orders", order(1L, false)).statusCode());
		assertEquals(0, ib.count("mktData"));
	}

	@Test
	void snapshot() throws Exception {
		start(false, true);
		ib.onMktData = (id, snapshot) -> {
			callbacks.tickPrice(id, 1, 500.0, new TickAttrib());
			callbacks.tickPrice(id, 2, 500.1, new TickAttrib());
			callbacks.tickSnapshotEnd(id);
		};
		HttpResponse<String> r = send("POST", "/v1/snapshots", "{\"instrument\":" + SPY + ",\"field\":\"ASK\"}");
		assertEquals(200, r.statusCode(), r.body());
		assertEquals(500.0, json(r).get("bid").asDouble());
		assertEquals(500.1, json(r).get("ask").asDouble());
		assertFalse(json(r).has("delayed"), "live ticks: no flag");
		assertTrue(state.snapshots.isEmpty());
	}

	@Test
	void aSnapshotOfDelayedTicksSaysSo() throws Exception {
		start(false, true);
		ib.onMktData = (id, snapshot) -> {
			callbacks.tickPrice(id, 66, 500.0, new TickAttrib());
			callbacks.tickPrice(id, 67, 500.1, new TickAttrib());
			callbacks.tickSnapshotEnd(id);
		};
		HttpResponse<String> r = send("POST", "/v1/snapshots", "{\"instrument\":" + SPY + "}");
		assertEquals(200, r.statusCode(), r.body());
		assertEquals(500.0, json(r).get("bid").asDouble(), "delayed codes are folded into the live fields");
		assertTrue(json(r).get("delayed").asBoolean(), r.body());
	}

	@Test
	void snapshotTimesOut() throws Exception {
		start(false, true);
		HttpResponse<String> r = send("POST", "/v1/snapshots", "{\"instrument\":" + SPY + ",\"timeoutMs\":100}");
		assertEquals(504, r.statusCode());
	}

	@Test
	void history() throws Exception {
		start(false, true);
		ib.onHistory = (id, c) -> {
			callbacks.historicalData(id, new com.ib.client.Bar("20261002", 1, 2, 0.5, 1.5,
					Decimal.get(BigDecimal.valueOf(1000)), 10, Decimal.get(BigDecimal.valueOf(1.2))));
			callbacks.historicalDataEnd(id, "", "");
		};
		HttpResponse<String> r = send("POST", "/v1/history",
				"{\"instrument\":" + SPY + ",\"end\":\"20261003 16:00:00\",\"duration\":\"10 Y\"}");
		assertEquals(200, r.statusCode(), r.body());
		assertEquals(1, json(r).get("bars").size());
		assertTrue(ib.calls.stream().anyMatch(c -> c.endsWith("SPY 20261003 16:00:00|10 Y|1 day|TRADES|true")),
				ib.calls.toString());
	}

	@Test
	void historyPacingNamesItsWait() throws Exception {
		start(false, true);
		ib.onHistory = (id, c) -> callbacks.error(id, 0L, 162,
				"Historical data request pacing violation, wait 15 seconds", null);
		HttpResponse<String> r = send("POST", "/v1/history", "{\"instrument\":" + SPY + "}");
		assertEquals(429, r.statusCode(), r.body());
		assertTrue(json(r).get("retryable").asBoolean());
		assertEquals("15", r.headers().firstValue("Retry-After").orElse(""));
	}

	@Test
	void resolveFoundAndNotFound() throws Exception {
		start(false, true);
		ib.onDetails = (id, c) -> {
			if ("SPY".equals(c.symbol())) {
				ContractDetails d = new ContractDetails();
				c.conid(756733);
				d.contract(c);
				d.marketName("SPY");
				callbacks.contractDetails(id, d);
				callbacks.contractDetailsEnd(id);
			} else {
				callbacks.error(id, 0L, 200, "No security definition has been found for the request", null);
			}
		};
		HttpResponse<String> r = send("POST", "/v1/contracts/resolve", "{\"instrument\":" + SPY + "}");
		assertEquals(200, r.statusCode(), r.body());
		assertEquals("756733", json(r).get("instrument").get("brokerId").asText());
		assertEquals(404, send("POST", "/v1/contracts/resolve",
				"{\"instrument\":{\"symbol\":\"NOPE\",\"type\":\"STOCK\"}}").statusCode());
	}

	private static String order(long clientOrderId, boolean modify) {
		return "{\"clientOrderId\":" + clientOrderId + ",\"tag\":\"4\",\"instrument\":" + SPY
				+ ",\"side\":\"BUY\",\"quantity\":100,\"type\":\"LIMIT\",\"limitPrice\":500.0,\"timeInForce\":\"DAY\""
				+ (modify ? ",\"modify\":true" : "") + "}";
	}

	@Test
	void aNewOrderAndAModificationAreRefusedWhenOrdersAreDisabled() throws Exception {
		start(false, true);
		state.nextOrderId.set(10);
		HttpResponse<String> r = send("POST", "/v1/orders", order(7001L, false));
		assertEquals(403, r.statusCode());
		assertTrue(json(r).get("error").asText().contains("BRIDGE_ORDERS_ENABLED"));
		assertEquals(403, send("POST", "/v1/orders", order(7001L, true)).statusCode(), "a modification is an order too");
		assertEquals(0, ib.count("placeOrder"));
	}

	/**
	 * A cancel is orthogonal to order enablement: it only reduces risk. An order placed before the switch was turned off
	 * is known again from the journal after the restart that turned it off, and can be cancelled; an id the bridge does not know is a 404, not
	 * a 403; and the other conditions of a cancel (the token, the connection to IB) still apply.
	 */
	@Test
	void aCancelPassesWhenOrdersAreDisabled() throws Exception {
		EventLog journal = EventLog.inMemory(1000, System.currentTimeMillis());
		journal.recordOrder(new EventLog.OrderRecord(7001L, 10, "4", Model.Instrument.stock("SPY", "SMART", "USD")));
		start(false, true, null, journal);
		assertEquals(202, send("DELETE", "/v1/orders/7001", null).statusCode());
		assertTrue(ib.calls.contains("cancelOrder 10"));
		assertEquals(404, send("DELETE", "/v1/orders/9999", null).statusCode(), "an unknown id is not a refusal of the switch");
		assertEquals(1, ib.count("cancelOrder"));
		assertEquals(403, send("POST", "/v1/orders", order(7002L, false)).statusCode(), "the switch still keeps new orders out");
	}

	@Test
	void aCancelWithOrdersDisabledStillNeedsTheTokenAndTheConnection() throws Exception {
		EventLog journal = EventLog.inMemory(1000, System.currentTimeMillis());
		journal.recordOrder(new EventLog.OrderRecord(7001L, 10, "4", Model.Instrument.stock("SPY", "SMART", "USD")));
		start(false, true, TOKEN, journal);
		assertEquals(401, send("DELETE", "/v1/orders/7001", null).statusCode());
		assertEquals(0, ib.count("cancelOrder"));
		assertEquals(202, send("DELETE", "/v1/orders/7001", null, "Bearer " + TOKEN).statusCode());
		assertEquals(1, ib.count("cancelOrder"));
		ib.connected = false;
		state.connected(false, null);
		assertEquals(503, send("DELETE", "/v1/orders/7001", null, "Bearer " + TOKEN).statusCode(), "no connection to IB, nothing is sent");
		assertEquals(1, ib.count("cancelOrder"));
	}

	@Test
	void placeModifyCancelWhenEnabled() throws Exception {
		start(true, true);
		assertEquals(503, send("POST", "/v1/orders", order(7001L, false)).statusCode(), "no order id from IB yet");
		state.nextOrderId.set(10);
		HttpResponse<String> r = send("POST", "/v1/orders", order(7001L, false));
		assertEquals(202, r.statusCode(), r.body());
		assertEquals(7001, json(r).get("clientOrderId").asLong());
		assertTrue(ib.calls.contains("placeOrder 10 BUY 100 LMT 500.0"), ib.calls.toString());
		assertEquals("#7001#4", ib.orders.get(0).orderRef(), "IB gets the reference with the client order id and the tag");
		assertEquals(10, ib.orders.get(0).orderId(), "and the order carries the broker id it was claimed under");
		EventLog.OrderRecord recorded = hub.eventLog().orders().get(0);
		assertTrue(recorded.placedAt() != null && java.time.Instant.parse(recorded.placedAt()) != null, "the record has its placement time");
		assertEquals(java.util.List.of(7001L), hub.eventLog().unfinishedOrders().stream().map(EventLog.OrderRecord::clientOrderId).toList(),
				"an order with no status yet is one the bridge has not seen end");
		assertEquals(409, send("POST", "/v1/orders", order(7001L, false)).statusCode());
		assertEquals(202, send("POST", "/v1/orders", order(7001L, true)).statusCode());
		assertEquals(10, ib.orders.get(1).orderId(), "a modification carries the same broker id");
		assertEquals(2, ib.calls.stream().filter(c -> c.startsWith("placeOrder 10 ")).count());
		assertEquals(404, send("POST", "/v1/orders", order(7002L, true)).statusCode());
		assertEquals(202, send("DELETE", "/v1/orders/7001", null).statusCode());
		assertTrue(ib.calls.contains("cancelOrder 10"));
		assertEquals(404, send("DELETE", "/v1/orders/9999", null).statusCode());
		assertEquals(11, state.nextOrderId.get());
	}

	/**
	 * An order refused for what it says (400) claims nothing: its client order id stays free, no broker id is used and no record is kept, so
	 * the same request corrected is taken (it used to be refused as used), and a cancel of the refused one is an unknown id and goes nowhere.
	 */
	@Test
	void anOrderRefusedForWhatItSaysClaimsNothing() throws Exception {
		start(true, true);
		state.nextOrderId.set(10);
		String[] bad = {
				order(7001L, false).replace("\"quantity\":100", "\"quantity\":0"),
				order(7001L, false).replace("\"type\":\"LIMIT\"", "\"type\":\"ICEBERG\""),
				order(7001L, false).replace("\"timeInForce\":\"DAY\"", "\"timeInForce\":\"FOK\""),
				order(7001L, false).replace(",\"limitPrice\":500.0", ""),
				order(7001L, false).replace("\"side\":\"BUY\"", "\"side\":\"HOLD\""),
				order(7001L, false).replace(SPY, SPY.replace("}", ",\"multiplier\":\"1,000\"}")),
				order(7001L, false).replace("\"tag\":\"4\"", "\"tag\":\"" + "t".repeat(OrderRefs.MAX_LENGTH) + "\"") };
		for (String body : bad) {
			HttpResponse<String> r = send("POST", "/v1/orders", body);
			assertEquals(400, r.statusCode(), body + " " + r.body());
			assertTrue(state.ibIdByClientOrderId.isEmpty(), "no client id was claimed: " + body);
			assertTrue(state.ordersByIbId.isEmpty(), "no broker id was booked: " + body);
			assertEquals(10, state.nextOrderId.get(), "no broker id was used: " + body);
			assertEquals(0, state.orderIdFloor.get(), "the floor did not move: " + body);
			assertTrue(hub.eventLog().orders().isEmpty(), "no record was kept: " + body);
		}
		assertEquals(0, ib.count("placeOrder"));
		assertEquals(404, send("DELETE", "/v1/orders/7001", null).statusCode(), "a refused order is not one to cancel");
		assertEquals(0, ib.count("cancelOrder"));

		assertEquals(202, send("POST", "/v1/orders", order(7001L, false)).statusCode(), "the same client id, corrected, is taken");
		assertTrue(ib.calls.contains("placeOrder 10 BUY 100 LMT 500.0"), "and gets the first broker id: " + ib.calls);
		assertEquals(11, state.nextOrderId.get());
	}

	/**
	 * The order is looked at first: whatever is wrong with the session, the link or the id, an order that is wrong by itself is a 400, which no
	 * retry can change, where a good one gets the 503 that says to try again.
	 */
	@Test
	void anOrderThatIsWrongByItselfIsRefusedWith400WhateverTheStateOfTheSessionTheLinkOrTheId() throws Exception {
		start(true, false);
		String bad = order(7001L, false).replace("\"quantity\":100", "\"quantity\":0");
		assertEquals(400, send("POST", "/v1/orders", bad).statusCode(), "disconnected");
		assertEquals(503, send("POST", "/v1/orders", order(7001L, false)).statusCode(), "a good order waits for the session");
		state.connected(true, 222);
		ib.connected = true;
		state.nextOrderId.set(10);
		assertEquals(202, send("POST", "/v1/orders", order(7001L, false)).statusCode());
		assertEquals(400, send("POST", "/v1/orders", bad).statusCode(), "the id is used");
		assertEquals(400, send("POST", "/v1/orders", bad.replace("7001", "7099").replace("\"BUY\"", "\"BUY\",\"modify\":true")).statusCode(), "a modification of an unknown id");
		callbacks.error(-1, 0L, 1100, "Connectivity between IBKR and Trader Workstation has been lost.", null);
		assertEquals(400, send("POST", "/v1/orders", bad).statusCode(), "IB's link is down");
		assertEquals(503, send("POST", "/v1/orders", order(7002L, false)).statusCode(), "and a good order waits for it");
		assertEquals(1, ib.count("placeOrder"));
	}

	/** A modification refused for what it says leaves the order as it was: still known under its broker id, and not sent. */
	@Test
	void aModificationRefusedForWhatItSaysLeavesTheOrderAsItWas() throws Exception {
		start(true, true);
		state.nextOrderId.set(10);
		assertEquals(202, send("POST", "/v1/orders", order(7001L, false)).statusCode());
		assertEquals(400, send("POST", "/v1/orders", order(7001L, true).replace("\"quantity\":100", "\"quantity\":-5")).statusCode());
		assertEquals(10, state.ibIdByClientOrderId.get(7001L));
		assertEquals(1, ib.count("placeOrder"));
		assertEquals(202, send("DELETE", "/v1/orders/7001", null).statusCode());
		assertTrue(ib.calls.contains("cancelOrder 10"));
	}

	/**
	 * IB's error 1100 says that its link to the broker's servers is lost while the socket to the Gateway stays
	 * open, {@code placeOrder} is accepted locally and what IB does with the message is not documented: no order, modification or cancel is
	 * sent until 1101 or 1102, and the answer says why.
	 */
	@Test
	void whileIbsLinkToItsServersIsDownNoOrderModificationOrCancelIsSent() throws Exception {
		start(true, true);
		state.nextOrderId.set(10);
		assertTrue(json(send("GET", "/v1/status", null)).get("linkUp").asBoolean(), "up unless IB said otherwise");
		assertEquals(202, send("POST", "/v1/orders", order(7001L, false)).statusCode());
		callbacks.error(-1, 0L, 1100, "Connectivity between IBKR and Trader Workstation has been lost.", null);
		JsonNode status = json(send("GET", "/v1/status", null));
		assertFalse(status.get("linkUp").asBoolean(), "the status says so");
		assertTrue(status.get("connected").asBoolean(), "the socket to the Gateway is open: connected alone cannot tell");
		long placed = ib.count("placeOrder");

		HttpResponse<String> refused = send("POST", "/v1/orders", order(7002L, false));
		assertEquals(503, refused.statusCode(), refused.body());
		assertTrue(json(refused).get("retryable").asBoolean(), "nothing was sent: the caller may try again");
		String why = json(refused).get("error").asText();
		assertTrue(why.contains("IB's link to the broker's servers has been down since") && why.contains("(IB 1100)") && why.contains("no order is sent"), why);
		assertFalse(state.ibIdByClientOrderId.containsKey(7002L), "no client id was claimed");
		assertEquals(11, state.nextOrderId.get(), "and no broker id was used");
		assertEquals(503, send("POST", "/v1/orders", order(7001L, true)).statusCode(), "a modification is an order");
		HttpResponse<String> cancel = send("DELETE", "/v1/orders/7001", null);
		assertEquals(503, cancel.statusCode(), "a cancel that cannot be told to have gone out is not taken for one");
		assertTrue(json(cancel).get("error").asText().contains("no cancel is sent"), cancel.body());
		assertEquals(placed, ib.count("placeOrder"));
		assertEquals(0, ib.count("cancelOrder"));
		assertEquals(200, send("POST", "/v1/subscriptions", "{\"instrument\":" + SPY + ",\"tag\":\"2\"}").statusCode(), "quotes are not orders");

		callbacks.error(-1, 0L, 1100, "Connectivity between IBKR and Trader Workstation has been lost.", null);
		callbacks.error(-1, 0L, 1102, "Connectivity between IB and TWS has been restored- data maintained.", null);
		assertTrue(json(send("GET", "/v1/status", null)).get("linkUp").asBoolean());
		assertEquals(202, send("POST", "/v1/orders", order(7002L, false)).statusCode());
		assertEquals(202, send("DELETE", "/v1/orders/7001", null).statusCode());
		assertTrue(ib.calls.contains("cancelOrder 10"));
	}

	@Test
	void aNewSessionAndErrorsOfOtherKindsDoNotLeaveTheLinkDownOrBringItDown() throws Exception {
		start(true, true);
		state.nextOrderId.set(10);
		callbacks.error(-1, 0L, 1100, "Connectivity between IBKR and Trader Workstation has been lost.", null);
		assertEquals(503, send("POST", "/v1/orders", order(7001L, false)).statusCode());
		state.connected(false, null);
		state.connected(true, 222);
		state.nextOrderId.set(10);
		ib.connected = true;
		assertTrue(state.linkUp(), "a new session says nothing about a link lost on the old one");
		assertEquals(202, send("POST", "/v1/orders", order(7001L, false)).statusCode());
		callbacks.error(-1, 0L, 2110, "Connectivity between TWS and server is broken. It will be restored automatically.", null);
		callbacks.error(-1, 0L, 2105, "HMDS data farm connection is broken:ushmds", null);
		assertTrue(state.linkUp(), "only 1100 takes the link down; the data farms have their own report");
		assertEquals(202, send("DELETE", "/v1/orders/7001", null).statusCode());
	}

	private static final String TOKEN = "an-order-token-of-24-chars";

	/**
	 * The web server, the batch and whatever else shares the bridge's network namespace reach every route; with
	 * a token configured only a request that carries it places or cancels an order, and nothing reaches the broker without it.
	 */
	@Test
	void theOrderRoutesNeedTheBearerTokenWhenOneIsConfigured() throws Exception {
		start(true, true, TOKEN);
		state.nextOrderId.set(10);
		HttpResponse<String> none = send("POST", "/v1/orders", order(7001L, false));
		assertEquals(401, none.statusCode(), none.body());
		assertEquals("Bearer", none.headers().firstValue("WWW-Authenticate").orElse(null));
		assertTrue(json(none).get("error").asText().contains("nothing was sent to the broker"), none.body());
		assertFalse(none.body().contains(TOKEN), "the answer never quotes the token");
		assertEquals(401, send("POST", "/v1/orders", order(7001L, false), "Bearer a-wrong-token-of-24-chars").statusCode());
		assertEquals(401, send("POST", "/v1/orders", order(7001L, false), "Bearer " + TOKEN.substring(1)).statusCode(), "a prefix is no token");
		assertEquals(401, send("POST", "/v1/orders", order(7001L, false), "Bearer " + TOKEN + "x").statusCode(), "nor is a longer string");
		assertEquals(401, send("POST", "/v1/orders", order(7001L, false), "Basic " + TOKEN).statusCode(), "only the Bearer scheme");
		assertEquals(401, send("POST", "/v1/orders", order(7001L, false), TOKEN).statusCode(), "the scheme is required");
		assertEquals(401, send("POST", "/v1/orders", order(7001L, true), "Bearer ").statusCode());
		assertEquals(401, send("DELETE", "/v1/orders/7001", null).statusCode());
		assertEquals(401, send("GET", "/v1/orders", null).statusCode(), "the token is asked for before the method is looked at");
		assertEquals(401, send("POST", "/v1/orders", "{not json").statusCode(), "and before the body is read");
		assertEquals(0, ib.count("placeOrder"), "nothing without the token reached the broker");
		assertEquals(0, ib.count("cancelOrder"));
		assertEquals(10, state.nextOrderId.get(), "no order id was used");

		HttpResponse<String> placed = send("POST", "/v1/orders", order(7001L, false), "Bearer " + TOKEN);
		assertEquals(202, placed.statusCode(), placed.body());
		assertEquals(202, send("POST", "/v1/orders", order(7001L, true), "bearer  " + TOKEN + " ").statusCode(),
				"the scheme is not case-sensitive and the token may be surrounded by spaces");
		assertEquals(202, send("DELETE", "/v1/orders/7001", null, "Bearer " + TOKEN).statusCode());
		assertEquals(1, ib.count("cancelOrder"));
	}

	@Test
	void theTokenIsAskedForBeforeTheOrderSwitchIsLookedAt() throws Exception {
		start(false, true, TOKEN);
		assertEquals(401, send("POST", "/v1/orders", order(7001L, false)).statusCode(), "an unauthenticated caller learns nothing about the switch");
		HttpResponse<String> r = send("POST", "/v1/orders", order(7001L, false), "Bearer " + TOKEN);
		assertEquals(403, r.statusCode());
		assertTrue(json(r).get("error").asText().contains("BRIDGE_ORDERS_ENABLED"));
		assertEquals(0, ib.count("placeOrder"));
	}

	@Test
	void everyOtherRouteStaysOpenWhateverTheOrderTokenIs() throws Exception {
		start(true, true, TOKEN);
		assertEquals(200, send("GET", "/v1/status", null).statusCode());
		HttpResponse<String> sub = send("POST", "/v1/subscriptions", "{\"instrument\":" + SPY + "}");
		assertEquals(200, sub.statusCode(), sub.body());
		assertEquals(204, send("DELETE", "/v1/subscriptions/" + json(sub).get("subscriptionId").asInt(), null).statusCode());
		HttpRequest events = HttpRequest.newBuilder(URI.create("http://127.0.0.1:" + server.port() + "/v1/events")).build();
		HttpResponse<InputStream> stream = http.send(events, HttpResponse.BodyHandlers.ofInputStream());
		assertEquals(200, stream.statusCode());
		stream.body().close();
	}

	@Test
	void withoutAConfiguredTokenTheOrderRoutesAskForNone() throws Exception {
		start(true, true, null);
		state.nextOrderId.set(10);
		assertEquals(202, send("POST", "/v1/orders", order(7001L, false)).statusCode());
		assertEquals(202, send("POST", "/v1/orders", order(7002L, false), "Bearer anything").statusCode(), "a token nobody asked for is ignored");
	}

	/**
	 * Two requests with the same clientOrderId at the same moment (a second client, a retry that overtakes its
	 * original) must not both reach IB. In 2,000 rounds of the unclaimed check-then-act, 581 placed both.
	 */
	@Test
	void twoRequestsWithTheSameClientOrderIdAtOnceArePlacedOnce() throws Exception {
		start(true, true);
		state.nextOrderId.set(10);
		BrokerService service = new BrokerService(ib, state, true, hub.eventLog());
		for (int round = 0; round < 300; round++) {
			long id = 8000L + round;
			Model.OrderRequest r = Json.MAPPER.readValue(order(id, false), Model.OrderRequest.class);
			java.util.concurrent.CyclicBarrier gate = new java.util.concurrent.CyclicBarrier(2);
			java.util.concurrent.atomic.AtomicInteger accepted = new java.util.concurrent.atomic.AtomicInteger();
			java.util.concurrent.atomic.AtomicInteger refused = new java.util.concurrent.atomic.AtomicInteger();
			Runnable go = () -> {
				try {
					gate.await();
					service.placeOrder(r);
					accepted.incrementAndGet();
				} catch (ApiException e) {
					if (e.status() == 409) {
						refused.incrementAndGet();
					}
				} catch (Exception e) {
					throw new IllegalStateException(e);
				}
			};
			Thread a = new Thread(go);
			Thread b = new Thread(go);
			a.start();
			b.start();
			a.join();
			b.join();
			assertEquals(1, accepted.get(), "round " + round + ": exactly one request is placed");
			assertEquals(1, refused.get(), "round " + round + ": the other is refused with 409");
		}
		assertEquals(300, ib.calls.stream().filter(c -> c.startsWith("placeOrder ")).count(), "one IB order per clientOrderId");
	}

	@Test
	void badRequests() throws Exception {
		start(true, true);
		assertEquals(400, send("POST", "/v1/subscriptions", "{not json").statusCode());
		assertEquals(400, send("POST", "/v1/subscriptions", "{\"instrument\":{\"symbol\":\"X\",\"type\":\"BOND\"}}").statusCode());
		assertEquals(400, send("DELETE", "/v1/subscriptions/abc", null).statusCode());
		assertEquals(405, send("GET", "/v1/orders", null).statusCode());
		assertEquals(404, send("GET", "/v1/status/x", null).statusCode());
		assertEquals(404, send("GET", "/nothing", null).statusCode());
	}

	@Test
	void eventStreamDeliversStatusEventsAndHeartbeats() throws Exception {
		start(false, true);
		HttpRequest req = HttpRequest.newBuilder(URI.create("http://127.0.0.1:" + server.port() + "/v1/events")).build();
		HttpResponse<InputStream> r = http.send(req, HttpResponse.BodyHandlers.ofInputStream());
		assertEquals(200, r.statusCode());
		assertTrue(r.headers().firstValue("Content-Type").orElse("").startsWith("text/event-stream"));
		try (BufferedReader in = new BufferedReader(new InputStreamReader(r.body(), StandardCharsets.UTF_8))) {
			assertEquals("event: connection", in.readLine());
			assertTrue(in.readLine().contains("\"connected\":true"));
			assertEquals("", in.readLine());
			assertEquals("event: replay-complete", in.readLine());
			assertTrue(in.readLine().contains("\"replayed\":0"), "an empty replay still ends");
			assertEquals("", in.readLine());
			waitFor(() -> hub.clientCount() == 1);
			state.subscriptions.put(42, new Model.SubscriptionRequest(Model.Instrument.stock("SPY", "SMART", "USD"), "1", false, null));
			callbacks.tickPrice(42, 4, 501.0, new TickAttrib());
			assertTrue(in.readLine().matches("id: \\d+"), "every live event has an id");
			assertEquals("event: quote", in.readLine());
			assertTrue(in.readLine().contains("\"field\":\"LAST\""));
			assertEquals("", in.readLine());
			assertEquals(": heartbeat", in.readLine());
		}
	}

	/** Reads SSE frames as [id or "", event, data] until {@code n} frames of {@code event} have arrived. */
	private static java.util.List<String[]> readUntil(BufferedReader in, String event, int n) throws Exception {
		java.util.List<String[]> frames = new java.util.ArrayList<>();
		int seen = 0;
		String id = "";
		String name = null;
		String line;
		while (seen < n && (line = in.readLine()) != null) {
			if (line.startsWith("id: ")) {
				id = line.substring(4);
			} else if (line.startsWith("event: ")) {
				name = line.substring(7);
			} else if (line.startsWith("data: ")) {
				frames.add(new String[] { id, name, line.substring(6) });
				if (event.equals(name)) {
					seen++;
				}
				id = "";
				name = null;
			}
		}
		return frames;
	}

	private HttpResponse<InputStream> openEvents(String query, String lastEventId) throws Exception {
		HttpRequest.Builder b = HttpRequest.newBuilder(URI.create("http://127.0.0.1:" + server.port() + "/v1/events" + query));
		if (lastEventId != null) {
			b.header("Last-Event-ID", lastEventId);
		}
		return http.send(b.build(), HttpResponse.BodyHandlers.ofInputStream());
	}

	private void orderStatus(String status) {
		callbacks.orderStatus(10, status, Decimal.ZERO, Decimal.get(BigDecimal.valueOf(100)), 0, 1L, 0, 0, 11, null, 0);
	}

	@Test
	void reconnectingClientGetsMissedOrderEventsThenLiveOnesWithoutDuplicates() throws Exception {
		start(true, true);
		state.nextOrderId.set(10);
		assertEquals(202, send("POST", "/v1/orders", order(7001L, false)).statusCode());
		orderStatus("PreSubmitted");
		orderStatus("Submitted");
		orderStatus("Filled");
		java.util.List<EventLog.Entry> kept = hub.eventLog().after(0);
		assertEquals(3, kept.size());
		long firstId = kept.get(0).id();

		HttpResponse<InputStream> r = openEvents("", String.valueOf(firstId));
		try (BufferedReader in = new BufferedReader(new InputStreamReader(r.body(), StandardCharsets.UTF_8))) {
			java.util.List<String[]> replayed = readUntil(in, "order-status", 2);
			assertEquals("connection", replayed.get(0)[1], "current status first");
			assertEquals(String.valueOf(kept.get(1).id()), replayed.get(1)[0]);
			assertTrue(replayed.get(1)[2].contains("\"status\":\"Submitted\""));
			assertTrue(replayed.get(2)[2].contains("\"status\":\"Filled\""));
			waitFor(() -> hub.clientCount() == 1);
			orderStatus("Cancelled");
			java.util.List<String[]> live = readUntil(in, "order-status", 1);
			assertEquals("replay-complete", live.get(0)[1], "the replay ends before live events");
			assertTrue(live.get(0)[2].contains("\"replayed\":2"));
			String[] last = live.get(live.size() - 1);
			assertTrue(last[2].contains("Cancelled"));
			assertTrue(Long.parseLong(last[0]) > kept.get(2).id(), "ids keep increasing; nothing repeated at the seam");
		}
	}

	@Test
	void resumeByQueryParameterAndTruncationNotice() throws Exception {
		start(false, true);
		state.ordersByIbId.put(10, new BridgeState.OrderRef(7001L, "4", Model.Instrument.stock("SPY", "SMART", "USD")));
		orderStatus("Submitted");
		long id = hub.eventLog().after(0).get(0).id();
		HttpResponse<InputStream> r = openEvents("?lastEventId=" + (id - 1), null);
		try (BufferedReader in = new BufferedReader(new InputStreamReader(r.body(), StandardCharsets.UTF_8))) {
			java.util.List<String[]> frames = readUntil(in, "order-status", 1);
			assertEquals(String.valueOf(id), frames.get(frames.size() - 1)[0]);
		}
		HttpResponse<InputStream> old = openEvents("", "1");
		try (BufferedReader in = new BufferedReader(new InputStreamReader(old.body(), StandardCharsets.UTF_8))) {
			java.util.List<String[]> frames = readUntil(in, "order-status", 1);
			assertEquals("replay-truncated", frames.get(1)[1], "an id from before this process can't be fully replayed");
			assertTrue(frames.get(1)[2].contains("\"after\":1"));
		}
		assertEquals(400, openEvents("", "abc").statusCode());
	}

	/** The cursor of a client outlives the volume of the bridge. */
	@Test
	void aClientWithAnOlderCursorThanAFreshDurableJournalIsToldThatEventsMayBeMissing(@TempDir java.nio.file.Path dir) throws Exception {
		start(false, true, null, EventLog.open(dir, 1000, System.currentTimeMillis()));
		HttpResponse<InputStream> r = openEvents("", "5");
		try (BufferedReader in = new BufferedReader(new InputStreamReader(r.body(), StandardCharsets.UTF_8))) {
			java.util.List<String[]> frames = readUntil(in, "replay-complete", 1);
			assertEquals("connection", frames.get(0)[1]);
			assertEquals("replay-truncated", frames.get(1)[1], "a cursor from before this journal began: order events may be lost");
			assertTrue(frames.get(1)[2].contains("\"after\":5"), frames.get(1)[2]);
			assertEquals("replay-complete", frames.get(2)[1]);
		}
	}

	/** The status says whether the order events are journaled, so a client knows whether a restart of the bridge keeps them. */
	@Test
	void statusSaysWhetherTheOrderEventsAreJournaled(@TempDir java.nio.file.Path dir) throws Exception {
		start(false, true);
		assertFalse(json(send("GET", "/v1/status", null)).get("durable").asBoolean(), "BRIDGE_DATA_DIR unset: a restart loses the order events");
		server.stop();
		start(false, true, null, EventLog.open(dir, 1000, System.currentTimeMillis()));
		assertTrue(json(send("GET", "/v1/status", null)).get("durable").asBoolean());
	}

	private static BridgeState.OrderRef refOf(long clientOrderId) {
		return new BridgeState.OrderRef(clientOrderId, "4", Model.Instrument.stock("SPY", "SMART", "USD"));
	}

	/**
	 * IB's counter can come back lower than the ids this bridge has used (the Gateway's "Reset API order ID
	 * sequence", a lost settings volume); the new order must not take an id that belongs to an old order, whose statuses and fills would then
	 * be booked on it.
	 */
	@Test
	void theBrokerIdCounterNeverGoesBelowTheJournal(@TempDir java.nio.file.Path dir) throws Exception {
		EventLog log = EventLog.open(dir, 1000, System.currentTimeMillis());
		log.recordOrder(new EventLog.OrderRecord(6001, 500, "4", Model.Instrument.stock("SPY", "SMART", "USD")));
		log.recordOrder(new EventLog.OrderRecord(6002, 501, "4", Model.Instrument.stock("SPY", "SMART", "USD")));
		start(true, true, null, log);
		callbacks.nextValidId(10);
		assertEquals(502, state.nextOrderId.get(), "IB said 10; the journal has used up to 501");
		HttpResponse<String> r = send("POST", "/v1/orders", order(7001L, false));
		assertEquals(202, r.statusCode(), r.body());
		assertTrue(ib.calls.contains("placeOrder 502 BUY 100 LMT 500.0"), ib.calls.toString());
		assertEquals(502, state.ibIdByClientOrderId.get(7001L));
		assertEquals(6001L, state.ordersByIbId.get(500).clientOrderId(), "the old orders keep their ids");
		assertEquals(6002L, state.ordersByIbId.get(501).clientOrderId());
		callbacks.nextValidId(7);
		assertTrue(state.nextOrderId.get() >= 503, "also after the connection comes back: " + state.nextOrderId.get());
	}

	@Test
	void aBrokerIdOfAnotherOrderIsSkippedAndItsEventsStayWithIt() throws Exception {
		start(true, true);
		state.nextOrderId.set(10);
		state.ordersByIbId.put(10, refOf(6001));
		state.ordersByIbId.put(11, refOf(6002));
		HttpResponse<String> r = send("POST", "/v1/orders", order(7001L, false));
		assertEquals(202, r.statusCode(), r.body());
		assertTrue(ib.calls.contains("placeOrder 12 BUY 100 LMT 500.0"), ib.calls.toString());
		assertEquals(13, state.nextOrderId.get());
		assertEquals(6001L, state.ordersByIbId.get(10).clientOrderId());
		assertEquals(6002L, state.ordersByIbId.get(11).clientOrderId());
		assertEquals(7001L, state.ordersByIbId.get(12).clientOrderId());
		orderStatus("Filled"); // broker id 10
		java.util.List<EventLog.Entry> kept = hub.eventLog().after(0);
		assertEquals(1, kept.size());
		assertTrue(kept.get(0).json().contains("\"clientOrderId\":6001"), "a status for broker id 10 is the old order's: " + kept.get(0).json());
	}

	@Test
	void whenNoBrokerIdIsFreeTheOrderIsRefusedAndNothingIsClaimed() throws Exception {
		start(true, true);
		state.nextOrderId.set(10);
		for (int i = 10; i < 10 + BrokerService.MAX_SKIPPED_BROKER_IDS + 5; i++) {
			state.ordersByIbId.put(i, refOf(100_000L + i));
		}
		HttpResponse<String> r = send("POST", "/v1/orders", order(7001L, false));
		assertEquals(503, r.statusCode(), r.body());
		assertTrue(json(r).get("retryable").asBoolean());
		assertFalse(state.ibIdByClientOrderId.containsKey(7001L), "no client id is claimed for an order that was not placed");
		assertEquals(0, ib.count("placeOrder"));
	}

	// ---- the account (FR-BRK-33) ----

	/** What the broker sends for an account before it ends its first download: two values, one position and its clock. */
	private void feedAccount() {
		state.account.begin("DU*****67");
		callbacks.updateAccountValue("AccountCode", "DU1234567", "", "DU1234567");
		callbacks.updateAccountValue("NetLiquidation", "1012345.67", "USD", "DU1234567");
		callbacks.updatePortfolio(Contracts.toIb(new Model.Instrument("SPY", "STOCK", null, "ARCA", "USD", null, null, null, null, "756733", null)),
				Decimal.get(BigDecimal.valueOf(100)), 501.25, 50125.0, 480.5, 2075.0, 0.0, "DU1234567");
		callbacks.updateAccountTime("14:07");
	}

	@Test
	void theAccountIsServedOnceTheBrokerHasEndedItsFirstDownloadAndNeverBefore() throws Exception {
		start(true, true, "a-token-of-at-least-16-chars");
		HttpResponse<String> early = send("GET", "/v1/account", null);
		assertEquals(503, early.statusCode(), "no order token is needed, and nothing has been read yet: " + early.body());
		assertTrue(json(early).get("retryable").asBoolean());
		assertEquals("the account has not been read yet", json(early).get("error").asText());
		feedAccount();
		assertEquals(503, send("GET", "/v1/account", null).statusCode(), "half an account is never served");
		callbacks.accountDownloadEnd("DU1234567");
		state.account.pnlRequest(1007);
		callbacks.pnl(1007, 123.4, 2075.0, 0.0);

		HttpResponse<String> r = send("GET", "/v1/account", null);
		assertEquals(200, r.statusCode(), r.body());
		assertEquals("application/json", r.headers().firstValue("Content-Type").orElse(null));
		assertEquals("no-store", r.headers().firstValue("Cache-Control").orElse(null));
		JsonNode a = json(r);
		assertEquals("DU*****67", a.get("account").asText());
		assertEquals("14:07", a.get("brokerTime").asText());
		assertTrue(a.get("linkUp").asBoolean());
		assertTrue(a.has("updatedAt"));
		assertEquals(2, a.get("values").size());
		assertEquals("AccountCode", a.get("values").get(0).get("key").asText());
		assertEquals("DU*****67", a.get("values").get(0).get("value").asText());
		assertFalse(a.get("values").get(0).has("currency"));
		assertEquals("NetLiquidation", a.get("values").get(1).get("key").asText());
		assertEquals("1012345.67", a.get("values").get(1).get("value").asText());
		assertEquals("USD", a.get("values").get(1).get("currency").asText());
		JsonNode p = a.get("positions").get(0);
		assertEquals("SPY", p.get("instrument").get("symbol").asText());
		assertEquals("756733", p.get("instrument").get("brokerId").asText());
		assertEquals(100.0, p.get("quantity").asDouble());
		assertEquals(501.25, p.get("marketPrice").asDouble());
		assertEquals(480.5, p.get("averageCost").asDouble());
		assertEquals(123.4, a.get("pnl").get("daily").asDouble());
		assertEquals(2075.0, a.get("pnl").get("unrealized").asDouble());
		assertFalse(r.body().contains("DU1234567"), "the account id never leaves the bridge: " + r.body());
		assertTrue(BridgeHttpServer.lastHandlerVirtual, "handlers must run on virtual threads");
	}

	@Test
	void theAccountRouteNeedsTheSessionToBeUp() throws Exception {
		start(false, false);
		HttpResponse<String> r = send("GET", "/v1/account", null);
		assertEquals(503, r.statusCode(), r.body());
		assertEquals("broker disconnected", json(r).get("error").asText());
		assertTrue(json(r).get("retryable").asBoolean());
	}

	@Test
	void theAccountOfAnEarlierSessionIsNotServedAfterTheSessionEnds() throws Exception {
		start(false, true);
		feedAccount();
		callbacks.accountDownloadEnd("DU1234567");
		assertEquals(200, send("GET", "/v1/account", null).statusCode());
		callbacks.connectionClosed();
		HttpResponse<String> down = send("GET", "/v1/account", null);
		assertEquals(503, down.statusCode(), down.body());
		assertEquals("broker disconnected", json(down).get("error").asText());
		state.connected(true, 222);
		HttpResponse<String> next = send("GET", "/v1/account", null);
		assertEquals(503, next.statusCode(), "the next session has read nothing yet: " + next.body());
		assertEquals("the account has not been read yet", json(next).get("error").asText());
	}

	@Test
	void theAccountSaysWhenIBsLinkIsDownAndAFeedThatFailedSaysWhy() throws Exception {
		start(false, true);
		feedAccount();
		callbacks.accountDownloadEnd("DU1234567");
		callbacks.error(-1, 0L, 1100, "Connectivity between IBKR and Trader Workstation has been lost.", null);
		assertFalse(json(send("GET", "/v1/account", null)).get("linkUp").asBoolean(), "the lines may be old");
		callbacks.error(-1, 0L, 1102, "Connectivity between IB and Trader Workstation has been restored - data maintained.", null);
		assertTrue(json(send("GET", "/v1/account", null)).get("linkUp").asBoolean());

		// a feed whose request failed before the first download ended
		state.connected(false, null);
		state.connected(true, 222);
		state.account.begin("DU*****67");
		state.account.failed("321 the request was refused");
		HttpResponse<String> r = send("GET", "/v1/account", null);
		assertEquals(503, r.statusCode(), r.body());
		assertEquals("the account feed failed: 321 the request was refused", json(r).get("error").asText());
		assertTrue(json(r).get("retryable").asBoolean());
	}

	@Test
	void theAccountRouteIsAReadAtItsOwnPathOnly() throws Exception {
		start(false, true);
		HttpResponse<String> post = send("POST", "/v1/account", "{}");
		assertEquals(405, post.statusCode());
		assertEquals("GET", post.headers().firstValue("Allow").orElse(null));
		assertEquals(405, send("DELETE", "/v1/account", null).statusCode());
		assertEquals(405, send("PUT", "/v1/account", "{}").statusCode());
		assertEquals(404, send("GET", "/v1/account/x", null).statusCode());
		assertEquals(0, ib.count("accountUpdates") + ib.count("pnl "), "a read of what the bridge holds asks the broker for nothing");
	}

	private static void waitFor(java.util.function.BooleanSupplier cond) throws InterruptedException {
		long until = System.nanoTime() + TimeUnit.SECONDS.toNanos(5);
		while (!cond.getAsBoolean() && System.nanoTime() < until) {
			Thread.sleep(10);
		}
		assertTrue(cond.getAsBoolean());
	}
}
