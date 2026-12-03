package io.github.wildfly8.brokerbridge;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.time.Instant;
import java.util.List;
import java.util.concurrent.atomic.AtomicReference;

import org.junit.jupiter.api.Test;

import com.fasterxml.jackson.databind.JsonNode;

import io.github.wildfly8.brokerbridge.Model.Account;
import io.github.wildfly8.brokerbridge.Model.AccountPnl;
import io.github.wildfly8.brokerbridge.Model.AccountPosition;
import io.github.wildfly8.brokerbridge.Model.AccountValue;
import io.github.wildfly8.brokerbridge.Model.Instrument;

/** The latest of the account's lines (FR-BRK-33): readable after the broker's first download, sorted, masked, and never across sessions. */
class AccountFeedTest {

	private static final Instrument SPY = new Instrument("SPY", "STOCK", null, "ARCA", "USD", null, null, null, null, "756733", null);
	private static final Instrument SPY_CALL = new Instrument("SPY", "OPTION", null, null, "USD", "20261218", "CALL", 500.0, "100", "812345678", null);
	private static final Instrument SPY_PUT = new Instrument("SPY", "OPTION", null, null, "USD", "20261218", "PUT", 500.0, "100", "812345679", null);
	private static final Instrument QQQ = new Instrument("QQQ", "STOCK", null, "NASDAQ", "USD", null, null, null, null, "320227571", null);

	private final AtomicReference<Instant> now = new AtomicReference<>(Instant.parse("2026-12-03T22:07:12.345678Z"));
	private final AccountFeed feed = new AccountFeed(now::get);

	private void download() {
		assertTrue(feed.begin("DU*****67"));
		feed.value("NetLiquidation", "1012345.67", "USD");
		feed.value("AccountCode", "DU1234567", "");
		feed.position(SPY, 100, 501.25, 50125.0, 480.5, 2075.0, 0.0);
		feed.time("14:07");
		feed.end();
	}

	@Test
	void theAccountIsNotReadableBeforeTheBrokerHasEndedItsFirstDownload() {
		assertNull(feed.read(true), "no feed has begun");
		assertTrue(feed.begin("DU*****67"));
		feed.value("NetLiquidation", "1012345.67", "USD");
		feed.position(SPY, 100, 501.25, 50125.0, 480.5, 2075.0, 0.0);
		assertNull(feed.read(true), "half an account is never served");
		AccountFeed.Counts counts = feed.end();
		assertEquals(new AccountFeed.Counts(1, 1), counts);
		assertNotNull(feed.read(true));
	}

	@Test
	void theReadingIsSortedMaskedAndHoldsNoEmptyLine() {
		feed.begin("DU*****67");
		feed.value("NetLiquidation", "1012345.67", "USD");
		feed.value("AccountCode", "DU1234567", "");
		feed.value("CashBalance", "250100.00", "BASE");
		feed.value("CashBalance", "250100.00", "USD");
		feed.value("AccountType", "INDIVIDUAL", null);
		feed.position(SPY, 100, 501.25, 50125.0, 480.5, 2075.0, 0.0);
		feed.position(SPY_PUT, 2, 3.1, 620.0, 280.0, 60.0, 0.0);
		feed.position(QQQ, -10, 400.0, -4000.0, 390.0, -100.0, 0.0);
		feed.position(SPY_CALL, -1, 12.4, -1240.0, 1310.0, 70.0, 0.0);
		feed.position(new Instrument("IBM", "STOCK", null, "NYSE", "USD", null, null, null, null, "8314", null), 0, 0.0, 0.0, 0.0, 0.0, 0.0);
		feed.time("14:07");
		feed.end();

		Account a = feed.read(true);
		assertEquals("DU*****67", a.account());
		assertEquals("2026-12-03T22:07:12.345Z", a.updatedAt(), "milliseconds: it is a clock reading, not a measurement");
		assertEquals("14:07", a.brokerTime());
		assertTrue(a.linkUp());
		assertEquals(List.of(
				new AccountValue("AccountCode", "DU*****67", null),
				new AccountValue("AccountType", "INDIVIDUAL", null),
				new AccountValue("CashBalance", "250100.00", "BASE"),
				new AccountValue("CashBalance", "250100.00", "USD"),
				new AccountValue("NetLiquidation", "1012345.67", "USD")), a.values(),
				"by key then currency; an account id inside a value is masked; a blank currency is none");
		assertEquals(List.of("QQQ", "SPY", "SPY", "SPY"), a.positions().stream().map(p -> p.instrument().symbol()).toList(),
				"by symbol; a position at quantity 0 is not listed");
		assertEquals(List.of("STOCK", "OPTION", "OPTION", "STOCK"), a.positions().stream().map(p -> p.instrument().type()).toList(),
				"QQQ, then SPY's option contracts and its stock: by type, so OPTION comes before STOCK");
		assertEquals(List.of("CALL", "PUT"), a.positions().stream().map(p -> p.instrument().right()).filter(r -> r != null).toList(),
				"the same expiry and strike: by right");
		assertEquals(new AccountPosition(SPY_CALL, -1, 12.4, -1240.0, 1310.0, 70.0, 0.0), a.positions().get(1));
	}

	@Test
	void aPositionIsReplacedByItsContractAndLeavesAtQuantityZero() {
		feed.begin("DU*****67");
		feed.position(SPY, 100, 501.25, 50125.0, 480.5, 2075.0, 0.0);
		feed.position(SPY, 150, 502.0, 75300.0, 485.0, 2550.0, 0.0);
		feed.end();
		assertEquals(1, feed.read(true).positions().size(), "one line per contract: the latest");
		assertEquals(150.0, feed.read(true).positions().get(0).quantity());
		feed.position(SPY, 0, 502.0, 0.0, 0.0, 0.0, 12.0);
		assertEquals(0, feed.read(true).positions().size(), "the broker reports a closed position once at quantity 0");
	}

	@Test
	void aLineTheBrokerHasNoFigureForIsLeftOutOfTheJsonAndTheJsonHoldsNoUnmaskedAccount() throws Exception {
		feed.begin("DU*****67");
		feed.value("AccountCode", "DU1234567", "");
		feed.value("Cushion", "0.972", null);
		feed.position(SPY, 100, 501.25, null, null, null, null);
		feed.end();
		String json = Json.write(feed.read(false));
		assertFalse(json.contains("DU1234567"), "the account id is masked wherever it is: " + json);
		JsonNode a = Json.MAPPER.readTree(json);
		assertFalse(a.get("linkUp").asBoolean());
		assertFalse(a.has("brokerTime"), "none sent: left out, not null");
		assertFalse(a.has("pnl"), "none sent yet: left out");
		assertFalse(a.get("values").get(0).has("currency"));
		JsonNode p = a.get("positions").get(0);
		assertEquals(100.0, p.get("quantity").asDouble());
		assertEquals(501.25, p.get("marketPrice").asDouble());
		assertFalse(p.has("marketValue"));
		assertFalse(p.has("averageCost"));
		assertFalse(p.has("unrealizedPnl"));
		assertFalse(p.has("realizedPnl"));
		assertEquals("SPY", p.get("instrument").get("symbol").asText());
	}

	@Test
	void theTimeMovesWithTheValuesAndThePortfolioAndNotWithTheProfitAndLoss() {
		feed.begin("DU*****67");
		feed.value("NetLiquidation", "1.0", "USD");
		feed.end();
		String first = feed.read(true).updatedAt();
		now.set(Instant.parse("2026-12-03T22:10:00Z"));
		feed.pnl(123.4, 2145.0, 0.0);
		assertEquals(first, feed.read(true).updatedAt(), "the profit and loss has a subscription of its own");
		assertEquals(new AccountPnl(123.4, 2145.0, 0.0), feed.read(true).pnl());
		feed.position(SPY, 100, 501.25, 50125.0, 480.5, 2075.0, 0.0);
		assertEquals("2026-12-03T22:10:00Z", feed.read(true).updatedAt(), "a line of the portfolio moves it");
		now.set(Instant.parse("2026-12-03T22:12:00Z"));
		feed.time("14:12");
		assertEquals("14:12", feed.read(true).brokerTime());
		assertEquals("2026-12-03T22:12:00Z", feed.read(true).updatedAt());
		feed.pnl(null, null, null);
		assertNull(feed.read(true).pnl(), "a profit and loss with no figure is none");
	}

	@Test
	void aFeedBeginsOncePerSessionAndAnotherAfterTheSessionEnds() {
		download();
		assertFalse(feed.begin("DU*****67"), "the broker names its accounts again in the same session: nothing starts twice");
		assertNotNull(feed.read(true), "and what was read stays");
		feed.clear();
		assertNull(feed.read(true), "the session ended: no line of it is served");
		assertTrue(feed.begin("DU*****67"));
		assertNull(feed.read(true), "the next session starts empty");
	}

	@Test
	void aLineThatComesWhileNoFeedHasBegunIsDropped() {
		feed.value("NetLiquidation", "1.0", "USD");
		feed.position(SPY, 100, 1.0, 1.0, 1.0, 1.0, 1.0);
		feed.time("14:07");
		feed.pnl(1.0, 1.0, 1.0);
		assertNull(feed.end(), "nothing to end");
		assertNull(feed.read(true));
		download();
		feed.clear();
		// a late line of the session that ended
		feed.value("NetLiquidation", "2.0", "USD");
		feed.position(QQQ, 5, 1.0, 1.0, 1.0, 1.0, 1.0);
		assertNull(feed.end());
		assertNull(feed.read(true));
		assertTrue(feed.begin("DU*****67"));
		feed.end();
		assertEquals(0, feed.read(true).values().size(), "the next session does not inherit it");
		assertEquals(0, feed.read(true).positions().size());
	}

	@Test
	void aFailureIsTheReasonOfAReadingThatDidNotComeAndNothingAfterTheDownloadHasEnded() {
		assertNull(feed.reason());
		feed.failed("no feed has begun: nothing to fail");
		assertNull(feed.reason());
		feed.begin("DU*****67");
		feed.failed("321 the broker refused it");
		assertEquals("321 the broker refused it", feed.reason());
		assertNull(feed.read(true));
		feed.end();
		feed.failed("a later failure of the profit and loss");
		assertEquals("321 the broker refused it", feed.reason(), "the reason is kept as it was: it does not matter once the download has ended");
		feed.clear();
		assertNull(feed.reason(), "a reason belongs to the session");
	}

	@Test
	void theProfitAndLossRequestIsOwnedOnlyWhileAFeedRuns() {
		assertFalse(feed.owns(1007));
		feed.begin("DU*****67");
		assertFalse(feed.owns(-1), "no request was made yet: an error that belongs to no request is not the feed's");
		assertFalse(feed.owns(Integer.MIN_VALUE));
		feed.pnlRequest(1007);
		assertTrue(feed.owns(1007));
		assertFalse(feed.owns(1008));
		assertFalse(feed.owns(-1), "an error that belongs to no request is nobody's");
		feed.clear();
		assertFalse(feed.owns(1007));
	}

	@Test
	void twoReadsOfAnUnchangedAccountAreEqual() {
		download();
		assertEquals(feed.read(true), feed.read(true));
		assertEquals(Json.write(feed.read(true)), Json.write(feed.read(true)));
	}
}
