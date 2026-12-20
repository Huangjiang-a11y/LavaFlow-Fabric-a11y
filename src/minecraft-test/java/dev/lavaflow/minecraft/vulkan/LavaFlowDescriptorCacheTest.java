package dev.lavaflow.minecraft.vulkan;

import org.junit.jupiter.api.Test;

import java.util.ArrayList;
import java.util.List;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * Pins the identity rules of {@link LavaFlowDescriptorCache.Key}.
 *
 * <p>A key is the descriptor set layout handle a set was built for, plus the handles of the resources
 * bound in it. The layout has to take part in equality. Reloading shaders closes every pipeline, and
 * Vulkan may hand a pipeline compiled afterwards the layout handle just released, so an entry that
 * ignored which layout it belonged to would not miss the cache on such a reload — it would hit an entry
 * that only looks as if it matches. That is why the cache retires entries when a layout is destroyed,
 * and why this test exists: dropping {@code owner} from {@code equals} would read as a harmless
 * simplification while quietly restoring the aliasing.
 *
 * <p>Only the key arithmetic is covered here; exercising the cache itself needs a Vulkan device.
 */
class LavaFlowDescriptorCacheTest {
    private static final long LAYOUT = 0x0000_7F00_0000_1234L;
    private static final long OTHER_LAYOUT = 0x0000_7F00_0000_5678L;

    @Test
    void keysAgreeWhenLayoutAndResourcesAgree() {
        long[] resources = {0x1000L, 0x2000L};

        assertEquals(new LavaFlowDescriptorCache.Key(LAYOUT, resources),
                new LavaFlowDescriptorCache.Key(LAYOUT, resources.clone()));
    }

    @Test
    void keysDisagreeWhenOnlyTheLayoutDisagrees() {
        long[] resources = {0x1000L, 0x2000L};

        assertNotEquals(new LavaFlowDescriptorCache.Key(LAYOUT, resources),
                new LavaFlowDescriptorCache.Key(OTHER_LAYOUT, resources.clone()),
                "a recycled layout handle must not let a set built for another layout match");
    }

    @Test
    void keysDisagreeWhenOnlyAResourceDisagrees() {
        assertNotEquals(new LavaFlowDescriptorCache.Key(LAYOUT, new long[]{0x1000L, 0x2000L}),
                new LavaFlowDescriptorCache.Key(LAYOUT, new long[]{0x1000L, 0x3000L}),
                "a set bound to different resources is a different set");
    }

    @Test
    void keysDisagreeWhenOnlyResourceOrderDisagrees() {
        assertNotEquals(new LavaFlowDescriptorCache.Key(LAYOUT, new long[]{0x1000L, 0x2000L}),
                new LavaFlowDescriptorCache.Key(LAYOUT, new long[]{0x2000L, 0x1000L}),
                "resources are positional: the same two buffers at swapped bindings are not interchangeable");
    }

    @Test
    void equalKeysShareAHash() {
        long[] resources = {0x1000L, 0x2000L};

        assertEquals(new LavaFlowDescriptorCache.Key(LAYOUT, resources).hashCode(),
                new LavaFlowDescriptorCache.Key(LAYOUT, resources.clone()).hashCode());
    }

    /**
     * A key the cache keeps must not follow later writes to the array it was built from. Both callers
     * that build keys out of arrays they reuse — {@code pushDescriptors} and {@code bufferView} — rely on
     * this, and a key that kept the array would silently change what the cache had already accepted.
     */
    @Test
    void copiedKeysDoNotFollowTheCallersArray() {
        long layout = 0x0000_7F00_0000_1234L;
        long[] reused = {0x1000L, 0x2000L};
        LavaFlowDescriptorCache.Key probe = new LavaFlowDescriptorCache.Key(layout, reused);
        LavaFlowDescriptorCache.Key stored = probe.copy();

        reused[0] = 0x9999L;

        assertNotEquals(probe, stored, "a stored key must keep the values it was built from");
        assertEquals(new LavaFlowDescriptorCache.Key(layout, new long[]{0x1000L, 0x2000L}), stored);
    }

    private static LavaFlowDescriptorCache.Key key(long resource) {
        return new LavaFlowDescriptorCache.Key(LAYOUT, new long[]{resource});
    }

    private static List<LavaFlowDescriptorCache.Key> resourceKeys(int count) {
        List<LavaFlowDescriptorCache.Key> keys = new ArrayList<>(count);
        for (int i = 0; i < count; i++) keys.add(key(i));
        return keys;
    }

    @Test
    void retiredKeyPruneRemovesOldRetiredAndKeepsRecentAndLive() {
        long now = 1_000_000_000_000L;
        long grace = 60_000_000_000L;
        List<LavaFlowDescriptorCache.Key> keys = resourceKeys(256);
        for (int i = 0; i < 100; i++) {
            LavaFlowDescriptorCache.Key key = keys.get(i);
            key.retired = true;
            key.retiredAtNanos = now - grace - 1;
        }
        for (int i = 100; i < 156; i++) {
            LavaFlowDescriptorCache.Key key = keys.get(i);
            key.retired = true;
            key.retiredAtNanos = now - grace + 1;
        }

        assertEquals(100, LavaFlowDescriptorCache.pruneRetiredKeys(keys, now, grace));

        assertEquals(156, keys.size());
        int live = 0;
        int recent = 0;
        for (LavaFlowDescriptorCache.Key key : keys) {
            if (!key.retired) live++;
            else {
                recent++;
                assertTrue(key.retiredAtNanos > now - grace, "only old retired entries may leave");
            }
        }
        assertEquals(100, live);
        assertEquals(56, recent);
    }

    @Test
    void retiredKeyPruneIsSoftAtTheLimitUntilGracePasses() {
        long now = 1_000_000_000_000L;
        long grace = 60_000_000_000L;
        List<LavaFlowDescriptorCache.Key> keys = resourceKeys(300);
        for (int i = 0; i < keys.size(); i += 2) {
            LavaFlowDescriptorCache.Key key = keys.get(i);
            key.retired = true;
            key.retiredAtNanos = now;
        }

        assertEquals(0, LavaFlowDescriptorCache.pruneRetiredKeys(keys, now, grace));
        assertEquals(300, keys.size(), "soft limit: live and freshly retired keys stay above 256");

        assertEquals(150, LavaFlowDescriptorCache.pruneRetiredKeys(keys, now + grace, grace));
        assertEquals(150, keys.size(), "once old, every retired entry is cleared, not just half");
        for (LavaFlowDescriptorCache.Key key : keys) assertFalse(key.retired);
    }

    @Test
    void retiredKeyPruneClearsEveryOldRetiredEntryEvenBelowTheLimit() {
        long now = 1_000_000_000_000L;
        long grace = 60_000_000_000L;
        List<LavaFlowDescriptorCache.Key> keys = resourceKeys(256);
        for (LavaFlowDescriptorCache.Key key : keys) {
            key.retired = true;
            key.retiredAtNanos = now - grace - 1;
        }

        assertEquals(256, LavaFlowDescriptorCache.pruneRetiredKeys(keys, now, grace));
        assertEquals(0, keys.size());
    }

    @Test
    void retiredKeyPruneWithZeroGraceClearsImmediately() {
        long now = 1_000_000_000_000L;
        List<LavaFlowDescriptorCache.Key> keys = resourceKeys(256);
        for (LavaFlowDescriptorCache.Key key : keys) {
            key.retired = true;
            key.retiredAtNanos = now;
        }

        assertEquals(256, LavaFlowDescriptorCache.pruneRetiredKeys(keys, now, 0));
        assertEquals(0, keys.size());
    }

    @Test
    void pruneTriggerBacksOffAfterLargeListStaysOverSoftLimit() {
        assertEquals(256, LavaFlowDescriptorCache.nextPruneSize(100));
        assertEquals(256, LavaFlowDescriptorCache.nextPruneSize(255));
        assertEquals(384, LavaFlowDescriptorCache.nextPruneSize(256));
        assertEquals(576, LavaFlowDescriptorCache.nextPruneSize(384));
    }
}
