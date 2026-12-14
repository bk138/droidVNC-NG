package net.christianbeier.droidvnc_ng.root;

import android.graphics.PixelFormat;
import android.hardware.display.DisplayManager;
import android.hardware.display.VirtualDisplay;
import android.media.Image;
import android.media.ImageReader;
import android.util.Log;

import net.christianbeier.droidvnc_ng.MainService;

import java.nio.ByteBuffer;

/**
 * Feeds droidvnc-ng's libvncserver framebuffer from a {@link VirtualDisplay} backed by an
 * {@link ImageReader}, i.e. from the same DisplayManager mirror the MediaProjection path uses -
 * only without a MediaProjection token, which is why this has to run as the {@code system} user.
 *
 * <p>Every frame has to be pushed as a whole: libvncserver owns its own framebuffer and only
 * tracks dirty rectangles internally, so a mirroring update never needs to know where the
 * client is looking.</p>
 */
final class RootCapture implements ImageReader.OnImageAvailableListener {

    private static final String TAG = "RootVnc";

    private final DisplayManager mDisplayManager;
    private final int mWidth;
    private final int mHeight;
    private final int mDensityDpi;

    private ImageReader mImageReader;
    private VirtualDisplay mVirtualDisplay;
    private int mFrames;
    private long mLastFrameAt;

    RootCapture(DisplayManager displayManager, int width, int height, int densityDpi) {
        mDisplayManager = displayManager;
        mWidth = width;
        mHeight = height;
        mDensityDpi = densityDpi;
    }

    /**
     * Creates the virtual display. Must be called as the {@code system} user: DisplayManagerService
     * only accepts a mirroring virtual display for the "android" package / uid 1000, for any other
     * uid {@code createVirtualDisplay()} returns {@code null}.
     */
    boolean start() {
        try {
            mImageReader = ImageReader.newInstance(mWidth, mHeight, PixelFormat.RGBA_8888, 2);
            mImageReader.setOnImageAvailableListener(this, null);
            mVirtualDisplay = mDisplayManager.createVirtualDisplay("droidvnc-root",
                    mWidth, mHeight, mDensityDpi,
                    mImageReader.getSurface(),
                    DisplayManager.VIRTUAL_DISPLAY_FLAG_AUTO_MIRROR, null, null);
            if (mVirtualDisplay == null) {
                Log.e(TAG, "createVirtualDisplay returned null (uid " + android.os.Process.myUid()
                        + " is not allowed to mirror)");
                return false;
            }
            Log.i(TAG, "virtual display created: " + mVirtualDisplay.getDisplay().getDisplayId()
                    + ", " + mWidth + "x" + mHeight);
            return true;
        } catch (Throwable t) {
            Log.e(TAG, "capture start failed", t);
            return false;
        }
    }

    void stop() {
        if (mVirtualDisplay != null) {
            mVirtualDisplay.release();
            mVirtualDisplay = null;
        }
        if (mImageReader != null) {
            mImageReader.close();
            mImageReader = null;
        }
    }

    int getFrameCount() {
        return mFrames;
    }

    long getLastFrameAt() {
        return mLastFrameAt;
    }

    @Override
    public void onImageAvailable(ImageReader reader) {
        Image image = null;
        try {
            image = reader.acquireLatestImage();
            if (image == null) {
                return;
            }
            Image.Plane plane = image.getPlanes()[0];
            ByteBuffer buffer = plane.getBuffer();
            int rowStride = plane.getRowStride();

            // first frame of a new geometry (rotation, resolution change) needs a new framebuffer
            if (mWidth != MainService.vncGetFramebufferWidth()
                    || mHeight != MainService.vncGetFramebufferHeight()) {
                MainService.vncNewFramebuffer(mWidth, mHeight);
            }
            MainService.vncUpdateFramebuffer(buffer, rowStride);

            mLastFrameAt = System.currentTimeMillis();
            int frames = ++mFrames;
            if (frames == 1 || frames % 600 == 0) {
                Log.i(TAG, "frames=" + frames + " rowStride=" + rowStride);
            }
        } catch (Throwable t) {
            Log.w(TAG, "onImageAvailable: " + t);
        } finally {
            if (image != null) {
                image.close();
            }
        }
    }
}
