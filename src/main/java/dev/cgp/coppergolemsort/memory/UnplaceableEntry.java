package dev.cgp.coppergolemsort.memory;

import org.bukkit.Material;

/**
 * One "this item type had nowhere to go" mark.
 *
 * <p>{@code attempts} counts consecutive give-ups for the type without an
 * intervening successful deposit or a chest that could take it. It exists so
 * the retry window can back off: a mark that keeps coming back is evidence the
 * base window is too short for how saturated the storage is, and re-probing a
 * known-full base every 20 seconds costs a full trip each time. A single
 * failure still uses the configured window, so a chest placed next to a golem
 * is still noticed on a human timescale.
 */
public record UnplaceableEntry(Material itemType, long markedAtEpochMillis, int attempts) {

    /** Retries never wait longer than this, however often they keep failing:
     * five minutes is also the point where a dropped item would despawn, so
     * there is nothing to gain by going further. */
    public static final int MAX_TTL_SECONDS = 300;

    /** Legacy/unpersisted marks: one attempt, i.e. the plain configured TTL. */
    public UnplaceableEntry(Material itemType, long markedAtEpochMillis) {
        this(itemType, markedAtEpochMillis, 1);
    }

    public boolean isStale(long ttlSeconds, long nowEpochMillis) {
        return nowEpochMillis - markedAtEpochMillis > ttlSeconds * 1000L;
    }

    /**
     * The window this specific mark should be judged against: the configured
     * base, doubled per extra attempt, capped at {@link #MAX_TTL_SECONDS}.
     * Attempt 1 (a first failure) is exactly the configured value - that is
     * what keeps the "chest just got placed" case responsive.
     */
    public long effectiveTtlSeconds(long baseTtlSeconds) {
        long base = Math.max(1L, baseTtlSeconds);
        int shift = Math.min(4, Math.max(0, attempts - 1));
        return Math.min(base << shift, Math.max(base, MAX_TTL_SECONDS));
    }

    public boolean isStaleForRetry(long baseTtlSeconds, long nowEpochMillis) {
        return isStale(effectiveTtlSeconds(baseTtlSeconds), nowEpochMillis);
    }
}
