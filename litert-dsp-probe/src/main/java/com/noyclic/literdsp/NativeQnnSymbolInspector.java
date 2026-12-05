package com.noyclic.literdsp;

/**
 * Read-only inventory of QNN shared-library symbols.
 *
 * This class deliberately does not implement TFLite Delegate and never creates or destroys a
 * native delegate. Inference uses Qualcomm's packaged Java QnnDelegate API.
 */
public final class NativeQnnSymbolInspector {
    static {
        System.loadLibrary("qnn_dsp_probe_native");
    }

    private NativeQnnSymbolInspector() {}

    public static String inspect(String nativeLibraryDir) {
        if (nativeLibraryDir == null || nativeLibraryDir.isEmpty()) {
            return "nativeSymbolProbe=invalid-input";
        }
        return nativeInspect(nativeLibraryDir);
    }

    private static native String nativeInspect(String nativeLibraryDir);
}
