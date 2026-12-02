package dev.raya.cgp.memory;

import net.minecraft.world.item.Item;

/**
 * One item type on a copper chest's pickup list.
 *
 * <p>{@code notBeforeEpochMillis} is what makes the list self-correcting: a type that came back
 * unplaced goes to the back of the list and rests there for a while, so a chest holding nothing but
 * homeless stacks is left alone instead of being emptied and refilled once per trip.
 *
 * <p>{@code failures} counts consecutive give-ups without a delivery in between and doubles that
 * rest period each time, capped at {@link #MAX_WAIT_SECONDS}. A first failure still waits the
 * configured time, so a chest placed next to a golem is noticed on a human timescale.
 */
public record QueueEntry(Item item, long notBeforeEpochMillis, int failures) {

	/** Retries never rest longer than this, however often they keep failing. */
	public static final int MAX_WAIT_SECONDS = 300;

	public static QueueEntry fresh(Item item) {
		return new QueueEntry(item, 0L, 0);
	}

	public boolean isReady(long nowEpochMillis) {
		return nowEpochMillis >= notBeforeEpochMillis;
	}

	/** Back in the list, one more failure on the clock, resting for longer. */
	public QueueEntry retried(long nowEpochMillis, int baseSeconds) {
		int failures = this.failures + 1;
		int shift = Math.min(4, failures - 1);
		long base = Math.max(1L, baseSeconds);
		long seconds = Math.min(base << shift, Math.max(base, MAX_WAIT_SECONDS));
		return new QueueEntry(item, nowEpochMillis + seconds * 1000L, failures);
	}

	/** A delivery landed, so the type is welcome somewhere: the back-off starts from zero again. */
	public QueueEntry delivered() {
		return failures == 0 && notBeforeEpochMillis == 0L ? this : new QueueEntry(item, 0L, 0);
	}
}
