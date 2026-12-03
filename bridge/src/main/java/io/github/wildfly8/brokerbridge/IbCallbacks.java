package io.github.wildfly8.brokerbridge;

import java.time.Instant;
import java.util.Set;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import com.ib.client.Contract;
import com.ib.client.ContractDetails;
import com.ib.client.Decimal;
import com.ib.client.DefaultEWrapper;
import com.ib.client.Execution;
import com.ib.client.OrderState;
import com.ib.client.TickAttrib;

import io.github.wildfly8.brokerbridge.BridgeState.OrderRef;
import io.github.wildfly8.brokerbridge.Model.Bar;
import io.github.wildfly8.brokerbridge.Model.ErrorEvent;
import io.github.wildfly8.brokerbridge.Model.FillEvent;
import io.github.wildfly8.brokerbridge.Model.OptionValues;
import io.github.wildfly8.brokerbridge.Model.OrderStatusEvent;
import io.github.wildfly8.brokerbridge.Model.QuoteEvent;
import io.github.wildfly8.brokerbridge.Model.SnapshotEnd;
import io.github.wildfly8.brokerbridge.Model.SubscriptionRequest;

/** Turns IB callbacks into neutral events and completes pending requests. */
class IbCallbacks extends DefaultEWrapper {

	private static final Logger log = LoggerFactory.getLogger(IbCallbacks.class);

	/** Notified of IB session changes so the connection can resubscribe or reconnect. */
	interface SessionListener {
		void closed();

		void restored(boolean dataLost);

		/** The broker has named the account the session manages (the first of its list): the account feed starts from here. */
		default void accountKnown(String account) {}
	}

	static final int NO_SECURITY = 200;
	/**
	 * Warnings: logged and published, but don't fail a pending request and are not the bridge's {@code lastError}. 202 ("Order
	 * Canceled - reason: ..."), 161 and 10148 are IB's plain answer to a cancel: the order's status says the rest, and as the
	 * bridge's last error they were shown after every cancel and every expiring DAY order. They are still
	 * published as errors of their order, with IB's reason.
	 */
	private static final Set<Integer> WARNINGS = Set.of(399, 10167, 10197, 2174, 202, 161, 10148);
	/** The data farms' own status messages: each is a change worth a line. Every other 21xx message may repeat for every request. */
	private static final Set<Integer> FARM_STATUS = Set.of(2103, 2104, 2105, 2106, 2107, 2108, 2157, 2158);
	private static final SessionListener NO_LISTENER = new SessionListener() {
		@Override public void closed() {}
		@Override public void restored(boolean dataLost) {}
	};

	private final BridgeState state;
	private final EventHub hub;
	private final boolean ordersEnabled;
	private volatile SessionListener listener = NO_LISTENER;
	/** At most one line a minute of each repeating information message (2188 comes with every historical request). */
	private final RepeatGate repeats = new RepeatGate(60_000, System::currentTimeMillis);

	IbCallbacks(BridgeState state, EventHub hub, boolean ordersEnabled) {
		this.state = state;
		this.hub = hub;
		this.ordersEnabled = ordersEnabled;
	}

	void listener(SessionListener l) {
		this.listener = l;
	}

	// ---- market data ----

	@Override
	public void tickPrice(int reqId, int field, double price, TickAttrib attrib) {
		int code = QuoteFields.normalize(field);
		BridgeState.Snapshot snap = state.snapshots.get(reqId);
		if (snap != null) {
			snap.price(code, price, QuoteFields.isDelayed(field));
			return;
		}
		quote(reqId, code, price, null, null, null, QuoteFields.isDelayed(field));
	}

	@Override
	public void tickSize(int reqId, int field, Decimal size) {
		if (state.snapshots.containsKey(reqId)) {
			return;
		}
		quote(reqId, QuoteFields.normalize(field), null, number(size), null, null, QuoteFields.isDelayed(field));
	}

	@Override
	public void tickString(int reqId, int field, String value) {
		int code = QuoteFields.normalize(field);
		if (code != QuoteFields.LAST_TIMESTAMP || value == null) {
			return;
		}
		try {
			quote(reqId, code, null, null, null, Instant.ofEpochSecond(Long.parseLong(value.trim())).toString(), QuoteFields.isDelayed(field));
		} catch (NumberFormatException e) {
			log.debug("Ignoring timestamp tick {}", value);
		}
	}

	@Override
	public void tickOptionComputation(int reqId, int field, int tickAttrib, double impliedVol, double delta,
			double optPrice, double pvDividend, double gamma, double vega, double theta, double undPrice) {
		int code = QuoteFields.normalize(field);
		if (!QuoteFields.isOption(code)) {
			return;
		}
		OptionValues values = new OptionValues(nonNegative(impliedVol), computed(delta), computed(gamma),
				computed(theta), computed(vega), nonNegative(optPrice), nonNegative(undPrice));
		quote(reqId, code, null, null, values, null, QuoteFields.isDelayed(field));
	}

	@Override
	public void tickSnapshotEnd(int reqId) {
		BridgeState.Snapshot snap = state.snapshots.get(reqId);
		if (snap != null) {
			snap.end();
			return;
		}
		SubscriptionRequest sub = state.subscriptions.remove(reqId);
		if (sub != null) {
			hub.publish("snapshot-end", new SnapshotEnd(reqId, sub.tag()));
		}
	}

	/** {@code delayed}: the broker's field code was a delayed-data code, which {@link QuoteFields#normalize} folds into the live field; the event says so. */
	private void quote(int reqId, int code, Double price, Double size, OptionValues option, String time, boolean delayed) {
		SubscriptionRequest sub = state.subscriptions.get(reqId);
		if (sub == null) {
			return;
		}
		hub.publish("quote", new QuoteEvent(sub.tag(), reqId, QuoteFields.name(code), code, price, size, option,
				time != null ? time : Instant.now().toString(), delayed ? Boolean.TRUE : null));
	}

	// ---- history and contract details ----

	@Override
	public void historicalData(int reqId, com.ib.client.Bar bar) {
		BridgeState.History h = state.histories.get(reqId);
		if (h != null) {
			h.add(new Bar(bar.time(), bar.open(), bar.high(), bar.low(), bar.close(), number(bar.volume()),
					bar.count(), number(bar.wap())));
		}
	}

	@Override
	public void historicalDataEnd(int reqId, String start, String end) {
		BridgeState.History h = state.histories.get(reqId);
		if (h != null) {
			h.end();
		}
	}

	@Override
	public void contractDetails(int reqId, ContractDetails details) {
		BridgeState.Details d = state.details.get(reqId);
		if (d != null) {
			d.add(Contracts.fromIb(details));
		}
	}

	@Override
	public void contractDetailsEnd(int reqId) {
		BridgeState.Details d = state.details.get(reqId);
		if (d != null) {
			d.end();
		}
	}

	// ---- orders ----

	@Override
	public void nextValidId(int orderId) {
		state.nextOrderId.accumulateAndGet(Math.max(orderId, state.orderIdFloor.get()), Math::max);
	}

	/**
	 * The order the broker's order id belongs to: the record the bridge has or, when it has none, one rebuilt from the order reference the bridge
	 * itself sent with the order ({@link OrderRefs}), so that an order that works at the broker is not deaf after a restart that lost
	 * the journal. A reference of another shape, or an order id (0) that the broker gives to the orders of other clients, is not the bridge's.
	 */
	private OrderRef known(int ibId, String orderRef, Contract contract) {
		OrderRef ref = state.ordersByIbId.get(ibId);
		if (ref != null) {
			return ref;
		}
		OrderRefs.Parsed p = OrderRefs.decode(orderRef);
		if (p == null || ibId <= 0) {
			return null;
		}
		OrderRef rebuilt = new OrderRef(p.clientOrderId(), p.tag(), contract == null ? null : Contracts.fromIb(contract));
		Integer other = state.ibIdByClientOrderId.putIfAbsent(p.clientOrderId(), ibId);
		if (other != null) {
			log.warn("IB order {} carries client order id {}, which is broker order {} here: it is not entered", ibId, p.clientOrderId(), other);
			return null;
		}
		OrderRef raced = state.ordersByIbId.putIfAbsent(ibId, rebuilt);
		if (raced != null) {
			state.ibIdByClientOrderId.remove(p.clientOrderId(), ibId);
			return raced;
		}
		state.orderIdFloor.accumulateAndGet(ibId + 1, Math::max);
		hub.eventLog().recordOrder(new EventLog.OrderRecord(p.clientOrderId(), ibId, p.tag(), rebuilt.instrument(), Instant.now().toString()));
		log.info("Order {} (broker {}) was not known and is entered again from the order reference IB returned with it", p.clientOrderId(), ibId);
		return rebuilt;
	}

	@Override
	public void openOrder(int orderId, Contract contract, com.ib.client.Order order, OrderState orderState) {
		OrderRef ref = known(orderId, order == null ? null : order.orderRef(), contract);
		OrderSync sync = state.sync;
		if (ref != null && sync != null) {
			sync.open(ref.clientOrderId());
		}
	}

	@Override
	public void openOrderEnd() {
		OrderSync sync = state.sync;
		if (sync != null) {
			sync.openEnd();
		}
	}

	@Override
	public void completedOrder(Contract contract, com.ib.client.Order order, OrderState orderState) {
		OrderSync sync = state.sync;
		OrderRefs.Parsed p = order == null ? null : OrderRefs.decode(order.orderRef());
		if (sync != null && p != null) {
			sync.completed(p.clientOrderId(), orderState == null ? null : orderState.getStatus(), number(order.filledQuantity()),
					number(order.totalQuantity()));
		}
	}

	@Override
	public void completedOrdersEnd() {
		OrderSync sync = state.sync;
		if (sync != null) {
			sync.completedEnd();
		}
	}

	@Override
	public void orderStatus(int orderId, String status, Decimal filled, Decimal remaining, double avgFillPrice,
			long permId, int parentId, double lastFillPrice, int clientId, String whyHeld, double mktCapPrice) {
		OrderRef ref = state.ordersByIbId.get(orderId);
		if (ref == null) {
			log.debug("Status for an order this bridge didn't place: {} {}", orderId, status);
			return;
		}
		hub.publishOrderEvent("order-status", new OrderStatusEvent(ref.clientOrderId(), status, number(filled),
				number(remaining), avgFillPrice, lastFillPrice, String.valueOf(permId),
				parentId == 0 ? null : String.valueOf(parentId), ref.tag(), whyHeld, ref.instrument()));
	}

	@Override
	public void execDetails(int reqId, Contract contract, Execution e) {
		OrderRef ref = known(e.orderId(), e.orderRef(), contract);
		if (ref == null) {
			log.debug("Fill for an order this bridge didn't place: {}", e.orderId());
			return;
		}
		if (!hub.eventLog().firstFill(e.execId())) {
			log.debug("Fill {} already delivered", e.execId());
			return;
		}
		String side = switch (String.valueOf(e.side())) {
			case "BOT" -> "BOUGHT";
			case "SLD" -> "SOLD";
			default -> e.side();
		};
		hub.publishOrderEvent("fill", new FillEvent(ref.clientOrderId(), e.execId(), side, number(e.shares()), e.price(),
				e.avgPrice(), number(e.cumQty()), e.exchange(), String.valueOf(e.permId()), ref.tag(), e.time(),
				Contracts.fromIb(contract)));
	}

	// ---- the account ----

	@Override
	public void updateAccountValue(String key, String value, String currency, String accountName) {
		state.account.value(key, value, currency);
	}

	@Override
	public void updatePortfolio(Contract contract, Decimal position, double marketPrice, double marketValue, double averageCost,
			double unrealizedPNL, double realizedPNL, String accountName) {
		Double quantity = number(position);
		if (contract == null || quantity == null) {
			return;
		}
		state.account.position(Contracts.fromIb(contract), quantity, reported(marketPrice), reported(marketValue), reported(averageCost),
				reported(unrealizedPNL), reported(realizedPNL));
	}

	@Override
	public void updateAccountTime(String timeStamp) {
		state.account.time(timeStamp);
	}

	@Override
	public void accountDownloadEnd(String accountName) {
		AccountFeed.Counts read = state.account.end();
		if (read != null) {
			// counts only: what the account holds and is worth is in no log
			log.info("Account feed read: {} values, {} positions", read.values(), read.positions());
		}
	}

	@Override
	public void pnl(int reqId, double dailyPnL, double unrealizedPnL, double realizedPnL) {
		if (state.account.owns(reqId)) {
			state.account.pnl(reported(dailyPnL), reported(unrealizedPnL), reported(realizedPnL));
		}
	}

	// ---- session ----

	@Override
	public void managedAccounts(String accountsList) {
		state.accounts(Json.maskAccounts(accountsList));
		String first = firstAccount(accountsList);
		if (first != null) {
			listener.accountKnown(first);
		}
	}

	/** The first account of the broker's comma-separated list, or null when it names none. */
	static String firstAccount(String accountsList) {
		if (accountsList == null) {
			return null;
		}
		for (String name : accountsList.split(",")) {
			if (!name.isBlank()) {
				return name.trim();
			}
		}
		return null;
	}

	@Override
	public void connectionClosed() {
		log.warn("IB connection closed");
		state.connected(false, null);
		failPending(new ApiException(503, "broker disconnected", true));
		hub.publish("connection", state.status(ordersEnabled));
		listener.closed();
	}

	@Override
	public void error(Exception e) {
		log.warn("IB client error: {}", Json.maskAccounts(String.valueOf(e)));
	}

	@Override
	public void error(String str) {
		log.warn("IB client error: {}", Json.maskAccounts(str));
	}

	@Override
	public void error(int id, long errorTime, int code, String msg, String advancedOrderRejectJson) {
		String text = Json.maskAccounts(msg);
		if (state.account.owns(id)) {
			// a refusal of the account's profit-and-loss request: the feed's own, neither the connection's last error nor an event that the
			// engine or the portal would read as a broken session
			log.warn("IB error {} on the account feed (id {}): {}", code, id, text);
			state.account.failed(code + " " + text);
			return;
		}
		if (code == 2100 || code == 2101) {
			// IB takes the account's data subscription away (2100: another client asked for it) or refuses it (2101: clients hold another account). Neither
			// carries a request id, so they are told by their code: the reason of a reading that has not come. The line below stays as for any 21xx.
			state.account.failed(code + " " + text);
		}
		if (code >= 2100 && code < 2200 && !WARNINGS.contains(code)) {
			dataFarm(code, text);
			int held = FARM_STATUS.contains(code) ? 0 : repeats.admit(code);
			if (held >= 0) {
				log.info("IB {}: {}{}", code, text, held > 0 ? " (" + held + " more like it in the last minute)" : "");
			}
			return;
		}
		switch (code) {
			case 502 -> {
				// Handshake rejected. The socket often closes just after this. Wake the reconnect loop now, before
				// it marks the session up, or it connects again in the same breath and fills the Gateway's client table.
				log.warn("IB 502: {}", text);
				state.lastError("502 " + text);
				state.connected(false, null);
				hub.publish("connection", state.status(ordersEnabled));
				listener.closed();
				return;
			}
			case 1100 -> {
				log.warn("IB 1100: {}", text);
				state.lastError(code + " " + text);
				state.link(false);
				hub.publish("connection", state.status(ordersEnabled));
				return;
			}
			case 1101, 1102 -> {
				log.info("IB {}: {}", code, text);
				state.link(true);
				listener.restored(code == 1101);
				hub.publish("connection", state.status(ordersEnabled));
				return;
			}
			default -> { }
		}
		boolean warning = WARNINGS.contains(code);
		boolean retryable = isPacing(code, text);
		if (warning) {
			log.info("IB warning {} (id {}): {}", code, id, text);
		} else {
			log.warn("IB error {} (id {}): {}", code, id, text);
			state.lastError(code + " " + text);
		}
		OrderRef order = state.ordersByIbId.get(id);
		if (order != null) {
			hub.publishOrderEvent("error", new ErrorEvent(null, order.clientOrderId(), code, text, retryable));
			return;
		}
		if (!warning) {
			completeWithError(id, code, text, retryable);
		}
		hub.publish("error", new ErrorEvent(id < 0 ? null : id, null, code, text, retryable));
	}

	private void completeWithError(int id, int code, String text, boolean retryable) {
		BridgeState.Details d = state.details.get(id);
		if (d != null) {
			if (code == NO_SECURITY) {
				d.end();
			} else {
				d.done.completeExceptionally(failure(code, text, retryable));
			}
		}
		BridgeState.Snapshot s = state.snapshots.get(id);
		if (s != null) {
			s.done.completeExceptionally(failure(code, text, retryable));
		}
		BridgeState.History h = state.histories.get(id);
		if (h != null) {
			h.done.completeExceptionally(failure(code, text, retryable));
		}
		if (state.subscriptions.containsKey(id) && code == NO_SECURITY) {
			state.subscriptions.remove(id);
		}
	}

	private static ApiException failure(int code, String text, boolean retryable) {
		int status = retryable ? 429 : code == NO_SECURITY ? 404 : 502;
		return new ApiException(status, "broker error " + code + ": " + text, retryable,
				retryable ? ApiException.retryAfterSeconds(text) : null);
	}

	private void failPending(ApiException e) {
		state.snapshots.values().forEach(s -> s.done.completeExceptionally(e));
		state.histories.values().forEach(h -> h.done.completeExceptionally(e));
		state.details.values().forEach(d -> d.done.completeExceptionally(e));
	}

	/** "Market data farm connection is OK:usfarm" → usfarm up. */
	private void dataFarm(int code, String text) {
		int colon = text == null ? -1 : text.lastIndexOf(':');
		if (colon < 0) {
			return;
		}
		String farm = text.substring(colon + 1).trim();
		switch (code) {
			case 2104, 2106, 2107, 2108, 2158 -> state.dataFarm(farm, true);
			case 2103, 2105, 2157 -> state.dataFarm(farm, false);
			default -> { return; }
		}
		hub.publish("connection", state.status(ordersEnabled));
	}

	static boolean isPacing(int code, String text) {
		return code == 100 || code == 420
				|| (text != null && text.toLowerCase().contains("pacing violation"));
	}

	private static Double number(Decimal d) {
		return d == null || !d.isValid() ? null : d.value().doubleValue();
	}

	/** IB marks "not computed" with Double.MAX_VALUE or a negative sentinel. */
	private static Double nonNegative(double v) {
		return v == Double.MAX_VALUE || v < 0 ? null : v;
	}

	private static Double computed(double v) {
		return v == Double.MAX_VALUE || v == -2 ? null : v;
	}

	/** A figure of the account: IB marks "not reported" with Double.MAX_VALUE, and a figure that is no finite number cannot go into JSON. */
	private static Double reported(double v) {
		return v == Double.MAX_VALUE || Double.isNaN(v) || Double.isInfinite(v) ? null : v;
	}
}
