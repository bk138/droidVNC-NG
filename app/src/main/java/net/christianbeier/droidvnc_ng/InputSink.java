package net.christianbeier.droidvnc_ng;

import androidx.annotation.WorkerThread;

/**
 * Receives remote input from the native libvncserver callbacks.
 *
 * <p>By default {@link InputService} synthesizes input through an
 * {@link android.accessibilityservice.AccessibilityService} or through the app's own
 * {@link android.inputmethodservice.InputMethodService}. When a headless server runs inside the
 * app's own process tree (see {@code net.christianbeier.droidvnc_ng.root.RootDaemon}), input is
 * injected differently and can be handed to another sink instead:</p>
 *
 * <pre>
 * InputService.setRootInputSink(new RootInput(...));
 * </pre>
 *
 * <p>All methods are called from libvncserver's client threads, i.e. never from the main thread.</p>
 */
public interface InputSink {

    @WorkerThread
    void onPointerEvent(int buttonMask, int x, int y, long client);

    @WorkerThread
    void onKeyEvent(int down, long keysym, long client);

    @WorkerThread
    void onCutText(String text, long client);
}
