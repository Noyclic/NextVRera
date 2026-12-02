package com.noyclic.literdsp;

import org.tensorflow.lite.Delegate;
import java.io.File;

/**
 * Isolated QNN external delegate wrapper with Per Op Profiling support.
 * The returned native handle is the actual TfLiteDelegate pointer from the QNN plugin.
 */
public final class NativeQnnExternalDelegate implements Delegate {
    static {
        System.loadLibrary("qnn_dsp_probe_native");
    }

    public static final int PROFILING_BASIC = 1;
    public static final int PROFILING_PER_OP = 2;

    private long nativeHandle;
    public final int profilingLevel;

    private NativeQnnExternalDelegate(long handle, int level) {
        this.nativeHandle = handle;
        this.profilingLevel = level;
    }

    public static String inspect(String nativeLibraryDir) {
        return nativeInspect(nativeLibraryDir);
    }

    public static NativeQnnExternalDelegate create(
            File delegateLibrary,
            File backendLibrary,
            String skeletonDirectory,
            int profilingLevel) {
        if (delegateLibrary == null || !delegateLibrary.isFile()) {
            throw new IllegalArgumentException("QNN delegate library is missing.");
        }
        if (backendLibrary == null || !backendLibrary.isFile()) {
            throw new IllegalArgumentException("QNN DSP backend library is missing.");
        }
        if (skeletonDirectory == null || skeletonDirectory.isEmpty()) {
            throw new IllegalArgumentException("QNN DSP skeleton directory is empty.");
        }
        if (profilingLevel < PROFILING_BASIC || profilingLevel > PROFILING_PER_OP) {
            throw new IllegalArgumentException("Unsupported QNN profiling level: " + profilingLevel);
        }

        long handle = nativeCreateDelegate(
                delegateLibrary.getAbsolutePath(),
                backendLibrary.getAbsolutePath(),
                skeletonDirectory,
                profilingLevel);
        if (handle == 0L) {
            String error = nativeGetLastError();
            throw new IllegalStateException(
                    error == null || error.isEmpty()
                            ? "Qualcomm external delegate creation failed without an error callback."
                            : error);
        }
        return new NativeQnnExternalDelegate(handle, profilingLevel);
    }

    @Override
    public synchronized long getNativeHandle() {
        if (nativeHandle == 0L) {
            throw new IllegalStateException("QNN delegate has already been closed.");
        }
        return nativeHandle;
    }

    public synchronized byte[] readProfilingResult() {
        if (nativeHandle == 0L) {
            throw new IllegalStateException("QNN delegate has already been closed.");
        }
        return nativeGetProfilingResult(nativeHandle);
    }

    public synchronized void clearProfilingResult() {
        if (nativeHandle == 0L) {
            throw new IllegalStateException("QNN delegate has already been closed.");
        }
        nativeClearProfilingResult(nativeHandle);
    }

    @Override
    public synchronized void close() {
        long handle = nativeHandle;
        nativeHandle = 0L;
        if (handle != 0L) {
            nativeDestroyQnnDelegate(handle);
        }
    }

    private static native String nativeInspect(String nativeLibraryDir);
    private static native long nativeCreateDelegate(
            String delegateLibraryPath,
            String backendLibraryPath,
            String skeletonDirectory,
            int profilingLevel);
    private static native String nativeGetLastError();
    private static native byte[] nativeGetProfilingResult(long delegateHandle);
    private static native void nativeClearProfilingResult(long delegateHandle);
    private static native void nativeDestroyQnnDelegate(long delegateHandle);
}
