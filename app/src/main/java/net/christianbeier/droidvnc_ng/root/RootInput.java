package net.christianbeier.droidvnc_ng.root;

import android.app.Instrumentation;
import android.os.Build;
import android.os.SystemClock;
import android.util.Log;
import android.view.InputDevice;
import android.view.KeyCharacterMap;
import android.view.KeyEvent;
import android.view.MotionEvent;

import net.christianbeier.droidvnc_ng.InputSink;

import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;

/**
 * Injects remote VNC input with public APIs only: {@link Instrumentation#sendPointerSync},
 * {@link Instrumentation#sendKeySync} and {@link Instrumentation#sendStringSync}.
 *
 * <p>This is used instead of {@code InputService}'s Accessibility / input method path when the
 * server runs as the {@code system} user (uid 1000), which holds {@code INJECT_EVENTS}. It is
 * called from libvncserver's client threads, which is exactly what {@link Instrumentation}
 * requires: it rejects calls from the app main thread with
 * {@code "Cannot be called from the main application thread"}.</p>
 *
 * <p>Touch coordinates arrive in framebuffer space; the framebuffer is a scaled mirror of the
 * physical display, so they are mapped back by {@code display / framebuffer}.</p>
 */
final class RootInput implements InputSink {

    private static final String TAG = "RootVnc";

    private final Instrumentation mInstrumentation = new Instrumentation();
    private final KeyCharacterMap mCharmap =
            KeyCharacterMap.load(KeyCharacterMap.VIRTUAL_KEYBOARD);

    private final int mDisplayWidth;
    private final int mDisplayHeight;
    private final int mFramebufferWidth;
    private final int mFramebufferHeight;

    private final ExecutorService mGestures = Executors.newSingleThreadExecutor();

    private boolean mShift;
    private boolean mCtrl;
    private boolean mAlt;
    private boolean mMeta;

    private boolean mDown;
    private long mDownTime;
    private int mLastMask;

    RootInput(int displayWidth, int displayHeight, int framebufferWidth, int framebufferHeight) {
        mDisplayWidth = displayWidth;
        mDisplayHeight = displayHeight;
        mFramebufferWidth = framebufferWidth;
        mFramebufferHeight = framebufferHeight;
        Log.i(TAG, "input: Instrumentation ready, display " + displayWidth + "x" + displayHeight
                + " framebuffer " + framebufferWidth + "x" + framebufferHeight);
    }

    @Override
    public void onPointerEvent(int buttonMask, int x, int y, long client) {
        if (mFramebufferWidth <= 0 || mDisplayWidth <= 0) {
            return;
        }
        final int px = clamp((int) ((long) x * mDisplayWidth / mFramebufferWidth), 0, mDisplayWidth - 1);
        final int py = clamp((int) ((long) y * mDisplayHeight / mFramebufferHeight), 0, mDisplayHeight - 1);

        if ((buttonMask & 1) != 0) {
            // left button: press, drag, release
            if (!mDown) {
                mDown = true;
                mDownTime = SystemClock.uptimeMillis();
                sendMotion(mDownTime, MotionEvent.ACTION_DOWN, px, py);
            } else {
                sendMotion(mDownTime, MotionEvent.ACTION_MOVE, px, py);
            }
        } else if (mDown) {
            mDown = false;
            sendMotion(mDownTime, MotionEvent.ACTION_UP, px, py);
        }

        if ((buttonMask & 4) != 0 && mLastMask == 0) {
            // right button: long press at the current position
            mGestures.execute(new Runnable() {
                @Override
                public void run() {
                    long t = SystemClock.uptimeMillis();
                    sendMotion(t, MotionEvent.ACTION_DOWN, px, py);
                    sleep(800);
                    sendMotion(t, MotionEvent.ACTION_UP, px, py);
                }
            });
        }

        if ((buttonMask & 8) != 0 && (mLastMask & 8) == 0) {
            // wheel up -> finger swipes down, i.e. content scrolls up
            mGestures.execute(new Swipe(px, py, true));
        }
        if ((buttonMask & 16) != 0 && (mLastMask & 16) == 0) {
            mGestures.execute(new Swipe(px, py, false));
        }

        mLastMask = buttonMask;
    }

    @Override
    public void onKeyEvent(int down, long keysym, long client) {
        final int ks = (int) keysym;
        final boolean isDown = down != 0;

        int modifierKey = modifierKeyCode(ks);
        if (modifierKey != 0) {
            setModifier(ks, isDown);
            sendKey(modifierKey, isDown, 0);
            return;
        }

        int keyCode = keyCodeFor(ks);
        if (keyCode == 0) {
            Log.w(TAG, "unmapped keysym 0x" + Integer.toHexString(ks));
            return;
        }
        int meta = currentMetaState();
        // printable ASCII: let KeyCharacterMap decide whether shift is part of the character
        if (ks >= 0x20 && ks <= 0x7E && (meta & KeyEvent.META_SHIFT_ON) == 0) {
            KeyEvent[] events = mCharmap.getEvents(new char[]{(char) ks});
            if (events != null && events.length > 0) {
                keyCode = events[0].getKeyCode();
                meta |= events[0].getMetaState();
            }
        }
        sendKey(keyCode, isDown, meta);
    }

    @Override
    public void onCutText(String text, long client) {
        if (text == null || text.length() == 0) {
            return;
        }
        try {
            mInstrumentation.sendStringSync(text);
        } catch (Throwable t) {
            Log.w(TAG, "sendStringSync: " + t);
        }
    }

    // ---- touch -------------------------------------------------------------------------------

    private void sendMotion(long downTime, int action, int x, int y) {
        long now = SystemClock.uptimeMillis();
        MotionEvent e = MotionEvent.obtain(downTime, now, action, x, y, 0);
        e.setSource(InputDevice.SOURCE_TOUCHSCREEN);
        try {
            mInstrumentation.sendPointerSync(e);
        } catch (Throwable t) {
            Log.w(TAG, "sendPointerSync " + action + ": " + t);
        } finally {
            e.recycle();
        }
    }

    private final class Swipe implements Runnable {

        private final int mX;
        private final int mY;
        private final boolean mDown;

        Swipe(int x, int y, boolean down) {
            mX = x;
            mY = y;
            mDown = down;
        }

        @Override
        public void run() {
            long t = SystemClock.uptimeMillis();
            int from = clamp(mDown ? mY - 150 : mY + 150, 0, mDisplayHeight - 1);
            int to = clamp(mDown ? mY + 150 : mY - 150, 0, mDisplayHeight - 1);
            sendMotion(t, MotionEvent.ACTION_DOWN, mX, from);
            for (int i = 1; i <= 6; i++) {
                sendMotion(t, MotionEvent.ACTION_MOVE, mX, from + (to - from) * i / 6);
                sleep(12);
            }
            sendMotion(t, MotionEvent.ACTION_UP, mX, to);
        }
    }

    // ---- keys --------------------------------------------------------------------------------

    // X11 keysyms of modifier keys
    private static final int XK_SHIFT_L = 0xFFE1;
    private static final int XK_SHIFT_R = 0xFFE2;
    private static final int XK_CONTROL_L = 0xFFE3;
    private static final int XK_CONTROL_R = 0xFFE4;
    private static final int XK_META_L = 0xFFE7;
    private static final int XK_META_R = 0xFFE8;
    private static final int XK_ALT_L = 0xFFE9;
    private static final int XK_ALT_R = 0xFFEA;
    private static final int XK_SUPER_L = 0xFFEB;
    private static final int XK_SUPER_R = 0xFFEC;

    private void setModifier(int ks, boolean down) {
        switch (ks) {
            case XK_SHIFT_L:
            case XK_SHIFT_R:
                mShift = down;
                break;
            case XK_CONTROL_L:
            case XK_CONTROL_R:
                mCtrl = down;
                break;
            case XK_ALT_L:
            case XK_ALT_R:
                mAlt = down;
                break;
            case XK_META_L:
            case XK_META_R:
            case XK_SUPER_L:
            case XK_SUPER_R:
                mMeta = down;
                break;
            default:
                break;
        }
    }

    private int currentMetaState() {
        int m = 0;
        if (mShift) {
            m |= KeyEvent.META_SHIFT_ON;
        }
        if (mCtrl) {
            m |= KeyEvent.META_CTRL_ON;
        }
        if (mAlt) {
            m |= KeyEvent.META_ALT_ON;
        }
        if (mMeta) {
            m |= KeyEvent.META_META_ON;
        }
        return m;
    }

    private static int modifierKeyCode(int ks) {
        switch (ks) {
            case XK_SHIFT_L:
            case XK_SHIFT_R:
                return KeyEvent.KEYCODE_SHIFT_LEFT;
            case XK_CONTROL_L:
            case XK_CONTROL_R:
                return KeyEvent.KEYCODE_CTRL_LEFT;
            case XK_ALT_L:
            case XK_ALT_R:
                return KeyEvent.KEYCODE_ALT_LEFT;
            case XK_META_L:
            case XK_META_R:
            case XK_SUPER_L:
            case XK_SUPER_R:
                return KeyEvent.KEYCODE_META_LEFT;
            default:
                return 0;
        }
    }

    private int keyCodeFor(int ks) {
        switch (ks) {
            case 0xFF08:
                return KeyEvent.KEYCODE_DEL;
            case 0xFF09:
                return KeyEvent.KEYCODE_TAB;
            case 0xFF0D:
                return KeyEvent.KEYCODE_ENTER;
            case 0xFF1B:
                return KeyEvent.KEYCODE_ESCAPE;
            case 0xFF50:
                return KeyEvent.KEYCODE_HOME;
            case 0xFF51:
                return KeyEvent.KEYCODE_DPAD_LEFT;
            case 0xFF52:
                return KeyEvent.KEYCODE_DPAD_UP;
            case 0xFF53:
                return KeyEvent.KEYCODE_DPAD_RIGHT;
            case 0xFF54:
                return KeyEvent.KEYCODE_DPAD_DOWN;
            case 0xFF55:
                return KeyEvent.KEYCODE_PAGE_UP;
            case 0xFF56:
                return KeyEvent.KEYCODE_PAGE_DOWN;
            case 0xFF57:
                return KeyEvent.KEYCODE_MOVE_END;
            case 0xFF63:
                return KeyEvent.KEYCODE_INSERT;
            case 0xFF7F:
                return KeyEvent.KEYCODE_NUM_LOCK;
            case 0xFF8D:
                return KeyEvent.KEYCODE_NUMPAD_ENTER;
            case 0xFF9D:
                return KeyEvent.KEYCODE_DPAD_CENTER;
            case 0xFFE5:
                return KeyEvent.KEYCODE_CAPS_LOCK;
            case 0xFFFF:
                return KeyEvent.KEYCODE_FORWARD_DEL;
            default:
                break;
        }
        if (ks >= 0xFFBE && ks <= 0xFFC9) {
            return KeyEvent.KEYCODE_F1 + (ks - 0xFFBE);
        }
        if (ks >= 0xFF95 && ks <= 0xFF9C) {
            return KeyEvent.KEYCODE_NUMPAD_0 + (ks - 0xFF95);
        }
        if (ks > 0x7E) {
            return 0;
        }
        KeyEvent[] events = mCharmap.getEvents(new char[]{(char) ks});
        if (events != null && events.length > 0) {
            return events[0].getKeyCode();
        }
        return 0;
    }

    private void sendKey(int keyCode, boolean down, int metaState) {
        long now = SystemClock.uptimeMillis();
        KeyEvent e = newKeyEvent(now, down ? KeyEvent.ACTION_DOWN : KeyEvent.ACTION_UP,
                keyCode, metaState);
        try {
            mInstrumentation.sendKeySync(e);
        } catch (Throwable t) {
            Log.w(TAG, "sendKeySync " + keyCode + ": " + t);
        }
    }

    private static KeyEvent newKeyEvent(long now, int action, int keyCode, int metaState) {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
            return new KeyEvent(now, now, action, keyCode, 0, metaState,
                    KeyCharacterMap.VIRTUAL_KEYBOARD, 0, 0, InputDevice.SOURCE_KEYBOARD);
        }
        return new KeyEvent(now, now, action, keyCode, 0, metaState);
    }

    // ---- misc --------------------------------------------------------------------------------

    private static int clamp(int v, int lo, int hi) {
        return v < lo ? lo : (v > hi ? hi : v);
    }

    private static void sleep(long ms) {
        try {
            Thread.sleep(ms);
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
        }
    }
}
