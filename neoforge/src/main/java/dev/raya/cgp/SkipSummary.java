package dev.raya.cgp;

import java.util.LinkedHashMap;
import java.util.Map;

/**
 * Collapses the per-chest skip log into one line per window.
 *
 * <p>A golem that cannot place an item walks every chest in range and logs a skip for each one, so a
 * single homeless item produced six figures of near-identical lines a day (170 MB of latest.log in
 * one morning). What actually matters is <em>which</em> items are homeless and how hard the golem is
 * trying - not the individual chest. This keeps the first, drops the repetition, and reports
 * "attempts over distinct chests" once per window instead.
 *
 * <p>Runs on the server thread only, so plain synchronization is enough.
 */
public final class SkipSummary {

	private static final long WINDOW_MS = 60_000L;
	private static final int TOP = 6;

	private static final class Stat {
		final Map<String, Integer> chests = new LinkedHashMap<>();
		int attempts;
	}

	private static final Map<String, Stat> stats = new LinkedHashMap<>();
	private static long windowStart = System.currentTimeMillis();

	private SkipSummary() {
	}

	/** One refused chest for one item. Called only when {@code similar-items.debug} is on. */
	public static synchronized void record(String item, String chest) {
		long now = System.currentTimeMillis();
		if (now - windowStart >= WINDOW_MS) {
			flush();
			windowStart = now;
		}
		Stat stat = stats.computeIfAbsent(item, k -> new Stat());
		stat.attempts++;
		stat.chests.merge(chest, 1, Integer::sum);
	}

	/** Emits the pending window and clears it. A silent window prints nothing at all. */
	public static synchronized void flush() {
		if (stats.isEmpty()) {
			return;
		}
		StringBuilder line = new StringBuilder("[cgp] skip summary (60s): ")
			.append(stats.size()).append(" item(s) with no matching chest | ");
		stats.entrySet().stream()
			.sorted((a, b) -> Integer.compare(b.getValue().attempts, a.getValue().attempts))
			.limit(TOP)
			.forEach(e -> line.append(e.getKey())
				.append(' ').append(e.getValue().attempts).append("x over ")
				.append(e.getValue().chests.size()).append(" chests; "));
		if (stats.size() > TOP) {
			line.append('+').append(stats.size() - TOP).append(" more");
		}
		ModLog.info(line.toString());
		stats.clear();
	}
}
