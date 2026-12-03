package io.github.wildfly8.brokerbridge;

import java.time.Instant;
import java.time.temporal.ChronoUnit;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.function.Supplier;

import io.github.wildfly8.brokerbridge.Model.Account;
import io.github.wildfly8.brokerbridge.Model.AccountPnl;
import io.github.wildfly8.brokerbridge.Model.AccountPosition;
import io.github.wildfly8.brokerbridge.Model.AccountValue;
import io.github.wildfly8.brokerbridge.Model.Instrument;

/**
 * The latest of what the broker reports about the account the session manages: its values, its portfolio and its profit and loss.
 * <p>
 * It holds neutral values only (no IB type: {@link IbCallbacks} turns the broker's callbacks into calls here), and it belongs to one session:
 * {@link BridgeState#connected} clears it when the session ends, so that a line of an earlier session is never served, and a line that arrives
 * while no feed has begun is dropped. It keeps the latest of each line only. The account counts as read ({@link #read}) once the broker has ended
 * its first download, so that a client never sees half an account.
 */
final class AccountFeed {

	/** What the log says of a reading: counts, never a value. */
	record Counts(int values, int positions) {}

	private static final Comparator<String> TEXT = Comparator.nullsFirst(Comparator.<String>naturalOrder());
	private static final Comparator<Double> NUMBER = Comparator.nullsFirst(Comparator.<Double>naturalOrder());
	private static final Comparator<AccountValue> BY_KEY = Comparator.comparing(AccountValue::key, TEXT).thenComparing(AccountValue::currency, TEXT);
	private static final Comparator<AccountPosition> BY_INSTRUMENT = Comparator
			.comparing((AccountPosition p) -> p.instrument().symbol(), TEXT)
			.thenComparing((AccountPosition p) -> p.instrument().type(), TEXT)
			.thenComparing((AccountPosition p) -> p.instrument().expiry(), TEXT)
			.thenComparing((AccountPosition p) -> p.instrument().strike(), NUMBER)
			.thenComparing((AccountPosition p) -> p.instrument().right(), TEXT)
			.thenComparing((AccountPosition p) -> p.instrument().brokerId(), TEXT);

	private final Supplier<Instant> clock;
	private final Map<String, AccountValue> values = new HashMap<>();
	private final Map<String, AccountPosition> positions = new HashMap<>();
	/** The masked account the feed reads; null until a feed has begun and again after {@link #clear}. */
	private String account;
	private String brokerTime;
	private Instant updatedAt;
	private boolean ended;
	private String reason;
	/** No profit-and-loss request yet. It is no id the broker can report an error under: its errors that belong to no request carry -1. */
	private static final int NO_REQUEST = Integer.MIN_VALUE;

	private int pnlRequest = NO_REQUEST;
	private AccountPnl pnl;

	AccountFeed() {
		this(Instant::now);
	}

	AccountFeed(Supplier<Instant> clock) {
		this.clock = clock;
	}

	/**
	 * Starts a feed for the (masked) account. False when this session's feed has begun already (the broker names its accounts again, or twice): it is
	 * asked for once per session.
	 */
	synchronized boolean begin(String maskedAccount) {
		if (account != null) {
			return false;
		}
		clear();
		account = maskedAccount;
		return true;
	}

	/** Drops everything: the session has ended, and no line of it is served again. */
	synchronized void clear() {
		account = null;
		brokerTime = null;
		updatedAt = null;
		ended = false;
		reason = null;
		pnlRequest = NO_REQUEST;
		pnl = null;
		values.clear();
		positions.clear();
	}

	/** The id under which the bridge asked for the account's profit and loss, so that its errors and its lines are told from any other request's. */
	synchronized void pnlRequest(int requestId) {
		this.pnlRequest = requestId;
	}

	synchronized boolean owns(int requestId) {
		return account != null && pnlRequest != NO_REQUEST && requestId == pnlRequest;
	}

	/** A line of the account's values; the account id inside the value is masked, a blank currency is none. */
	synchronized void value(String key, String value, String currency) {
		if (account == null || key == null) {
			return;
		}
		String cur = currency == null || currency.isBlank() ? null : currency;
		values.put(key + '\u0000' + (cur == null ? "" : cur), new AccountValue(key, Json.maskAccounts(value), cur));
		touch();
	}

	/** A line of the portfolio, by contract; a position the broker reports at quantity 0 leaves it. */
	synchronized void position(Instrument instrument, double quantity, Double marketPrice, Double marketValue, Double averageCost,
			Double unrealized, Double realized) {
		if (account == null || instrument == null) {
			return;
		}
		String key = key(instrument);
		if (quantity == 0) {
			positions.remove(key);
		} else {
			positions.put(key, new AccountPosition(instrument, quantity, marketPrice, marketValue, averageCost, unrealized, realized));
		}
		touch();
	}

	synchronized void time(String brokerClock) {
		if (account == null) {
			return;
		}
		brokerTime = brokerClock == null || brokerClock.isBlank() ? null : brokerClock.trim();
		touch();
	}

	/** The profit and loss has a subscription of its own: it does not say when the values or the portfolio last changed. */
	synchronized void pnl(Double daily, Double unrealized, Double realized) {
		if (account == null) {
			return;
		}
		pnl = daily == null && unrealized == null && realized == null ? null : new AccountPnl(daily, unrealized, realized);
	}

	/** The broker has ended its first download. Returns what the feed holds, or null when no feed has begun. */
	synchronized Counts end() {
		if (account == null) {
			return null;
		}
		ended = true;
		touch();
		return new Counts(values.size(), positions.size());
	}

	/** Why the feed has no reading, when a request for it failed; it does not matter once the first download has ended. */
	synchronized void failed(String why) {
		if (account != null && !ended) {
			reason = why;
		}
	}

	synchronized String reason() {
		return reason;
	}

	/** The latest of the account, or null while the broker has not ended its first download (or no feed has begun). */
	synchronized Account read(boolean linkUp) {
		if (account == null || !ended) {
			return null;
		}
		List<AccountValue> v = new ArrayList<>(values.values());
		v.sort(BY_KEY);
		List<AccountPosition> p = new ArrayList<>(positions.values());
		p.sort(BY_INSTRUMENT);
		return new Account(account, updatedAt.toString(), brokerTime, linkUp, List.copyOf(v), List.copyOf(p), pnl);
	}

	private void touch() {
		updatedAt = clock.get().truncatedTo(ChronoUnit.MILLIS);
	}

	/** The broker's contract id when there is one, else what names the contract. */
	private static String key(Instrument i) {
		if (i.brokerId() != null) {
			return i.brokerId();
		}
		return String.join("|", s(i.symbol()), s(i.type()), s(i.expiry()), s(i.right()), String.valueOf(i.strike()), s(i.currency()));
	}

	private static String s(String text) {
		return text == null ? "" : text;
	}
}
