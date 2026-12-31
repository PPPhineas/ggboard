package com.google.android.inputmethod.latin.asr;

/** Standalone JVM unit tests for ClipboardEnhancer pure helpers. */
public final class ClipboardEnhancerTest {
    private static void eq(Object expected, Object actual, String msg) {
        if (expected == null ? actual != null : !expected.equals(actual)) {
            throw new AssertionError(msg + ": expected=<" + expected + "> actual=<" + actual + ">");
        }
    }

    public static void main(String[] args) {
        // Screenshot path filter
        eq(true, ClipboardEnhancer.isScreenshotPath("/storage/emulated/0/Pictures/Screenshots/Screenshot_20261231_114249_com_discord.jpg"), "standard Honor screenshot");
        eq(true, ClipboardEnhancer.isScreenshotPath("/sdcard/DCIM/Screenshots/IMG_001.png"), "DCIM screenshots dir");
        eq(false, ClipboardEnhancer.isScreenshotPath("/storage/emulated/0/Pictures/Screenshots/.pending-1798-Screenshot.jpg"), "pending screenshot skipped");
        eq(false, ClipboardEnhancer.isScreenshotPath("/storage/emulated/0/Pictures/Screenshots/.trashed-1798-Screenshot.jpg"), "trashed screenshot skipped");
        eq(false, ClipboardEnhancer.isScreenshotPath("/storage/emulated/0/DCIM/Camera/IMG_20261231.jpg"), "camera photo skipped");
        eq(false, ClipboardEnhancer.isScreenshotPath(""), "empty path skipped");
        eq(false, ClipboardEnhancer.isScreenshotPath(null), "null path skipped");

        // Swipe dismiss thresholds
        eq(true, ClipboardEnhancer.shouldDismissSwipe(120f, 5f, 1, 100f, 60f), "swipe right dismiss");
        eq(true, ClipboardEnhancer.shouldDismissSwipe(-100f, 0f, 1, 100f, 60f), "swipe left dismiss");
        eq(false, ClipboardEnhancer.shouldDismissSwipe(50f, 0f, 1, 100f, 60f), "short horizontal snap back");
        eq(true, ClipboardEnhancer.shouldDismissSwipe(10f, -70f, 2, 100f, 60f), "swipe up dismiss");
        eq(false, ClipboardEnhancer.shouldDismissSwipe(0f, -30f, 2, 100f, 60f), "short up snap back");
        eq(false, ClipboardEnhancer.shouldDismissSwipe(0f, 90f, 2, 100f, 60f), "swipe down does not dismiss");
        eq(false, ClipboardEnhancer.shouldDismissSwipe(200f, -200f, 0, 100f, 60f), "undecided axis does not dismiss");

        System.out.println("ClipboardEnhancerTest: ALL ASSERTIONS PASSED");
    }
}
