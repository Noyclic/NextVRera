package com.noyclic.literdsp

/**
 * Verifies that this app's class-loader namespace can resolve Qualcomm's CDSP FastRPC client.
 *
 * QNN's DSP stub needs libcdsprpc.so to cross from the Android CPU process into the compute DSP.
 * A library file being present on /vendor is not sufficient: Android's linker namespace policy
 * must also make it visible to this app. The manifest declares it optional so unsupported devices
 * can still install the diagnostic APK.
 */
internal object FastRpcLibraryProbe {
    data class Result(
        val loadable: Boolean,
        val detail: String
    )

    fun inspect(
        loadLibrary: (String) -> Unit = { System.loadLibrary(it) }
    ): Result = try {
        loadLibrary(LIBRARY_BASENAME)
        Result(
            loadable = true,
            detail = "$LIBRARY_FILE loaded successfully in the app class-loader namespace."
        )
    } catch (error: UnsatisfiedLinkError) {
        Result(
            loadable = false,
            detail = "$LIBRARY_FILE is not loadable in the app class-loader namespace: " +
                (error.message ?: error.javaClass.simpleName)
        )
    } catch (error: SecurityException) {
        Result(
            loadable = false,
            detail = "$LIBRARY_FILE load was blocked: " +
                (error.message ?: error.javaClass.simpleName)
        )
    }

    private const val LIBRARY_BASENAME = "cdsprpc"
    private const val LIBRARY_FILE = "libcdsprpc.so"
}
