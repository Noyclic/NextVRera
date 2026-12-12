package com.noyclic.questphonexr.runtime

import android.content.ContentProvider
import android.content.ContentValues
import android.content.Intent
import android.content.pm.PackageManager
import android.database.Cursor
import android.database.MatrixCursor
import android.net.Uri
import android.os.Binder
import android.os.Process

/**
 * Read-only IPC endpoint used by libendxr_openxr inside a game process.
 *
 * The provider returns one ephemeral row. It never accepts writes and does
 * not persist controller state. Values older than 300 ms are returned neutral.
 */
class EndXrInputContentProvider : ContentProvider() {
    override fun onCreate(): Boolean = true

    override fun query(
        uri: Uri,
        projection: Array<out String>?,
        selection: String?,
        selectionArgs: Array<out String>?,
        sortOrder: String?
    ): Cursor? {
        if (uri.authority != AUTHORITY || uri.path != PATH) return null
        enforceAuthorizedCaller(uri)
        if (!selection.isNullOrBlank() || !selectionArgs.isNullOrEmpty() ||
            !sortOrder.isNullOrBlank()) {
            throw IllegalArgumentException("EndXR input snapshot does not support query filters.")
        }

        val snapshot = EndXrInputSnapshotStore.snapshotForIpc()
        val cursor = MatrixCursor(COLUMNS)
        cursor.addRow(
            arrayOf(
                snapshot.sequence,
                snapshot.updatedAtElapsedRealtimeNanos,
                snapshot.stale.asInt(),
                snapshot.left.active.asInt(),
                snapshot.left.trigger,
                snapshot.left.grip,
                snapshot.left.stickX,
                snapshot.left.stickY,
                snapshot.left.buttons,
                snapshot.right.active.asInt(),
                snapshot.right.trigger,
                snapshot.right.grip,
                snapshot.right.stickX,
                snapshot.right.stickY,
                snapshot.right.buttons,
                snapshot.headOrientation.active.asInt(),
                snapshot.headOrientationStale.asInt(),
                snapshot.headOrientationUpdatedAtElapsedRealtimeNanos,
                snapshot.headOrientation.x,
                snapshot.headOrientation.y,
                snapshot.headOrientation.z,
                snapshot.headOrientation.w,
                snapshot.handPoseStale.asInt(),
                snapshot.handPoseUpdatedAtElapsedRealtimeNanos,
                snapshot.leftHandPose.active.asInt(),
                snapshot.leftHandPose.x,
                snapshot.leftHandPose.y,
                snapshot.leftHandPose.z,
                snapshot.leftHandPose.qx,
                snapshot.leftHandPose.qy,
                snapshot.leftHandPose.qz,
                snapshot.leftHandPose.qw,
                snapshot.rightHandPose.active.asInt(),
                snapshot.rightHandPose.x,
                snapshot.rightHandPose.y,
                snapshot.rightHandPose.z,
                snapshot.rightHandPose.qx,
                snapshot.rightHandPose.qy,
                snapshot.rightHandPose.qz,
                snapshot.rightHandPose.qw,
                snapshot.leftHandJoints.active.asInt(),
                snapshot.leftHandJoints.toBlob(),
                snapshot.rightHandJoints.active.asInt(),
                snapshot.rightHandJoints.toBlob(),
                snapshot.handPipelineLatencyMs,
                snapshot.analyzerIngressElapsedRealtimeNanos
            )
        )

        if (projection.isNullOrEmpty()) return cursor
        val requested = projection.toSet()
        val unknown = requested - COLUMNS.toSet()
        if (unknown.isNotEmpty()) {
            cursor.close()
            throw IllegalArgumentException("Unknown EndXR input columns: ${unknown.joinToString()}")
        }
        return MatrixCursor(projection).also { projected ->
            if (cursor.moveToFirst()) {
                projected.addRow(projection.map { name ->
                    val index = cursor.getColumnIndexOrThrow(name)
                    when (cursor.getType(index)) {
                        Cursor.FIELD_TYPE_BLOB -> cursor.getBlob(index)
                        Cursor.FIELD_TYPE_FLOAT -> cursor.getDouble(index)
                        Cursor.FIELD_TYPE_INTEGER -> cursor.getLong(index)
                        Cursor.FIELD_TYPE_STRING -> cursor.getString(index)
                        else -> null
                    }
                }.toTypedArray())
            }
            cursor.close()
        }
    }

    private fun enforceAuthorizedCaller(uri: Uri) {
        val appContext = requireNotNull(context)
        val callingUid = Binder.getCallingUid()
        if (callingUid == Process.myUid()) {
            val attributedPackage = getCallingPackage()
            if (attributedPackage == null || attributedPackage == appContext.packageName) {
                val ownPackages = appContext.packageManager.getPackagesForUid(callingUid).orEmpty()
                if (ownPackages.size <= 1 || ownPackages.all { it == appContext.packageName }) {
                    return
                }
            }
            if (attributedPackage == appContext.packageName) return
            throw SecurityException("Input snapshot is private to the NextVRera package.")
        }

        // The paired probe is signed with the app and receives the signature
        // permission. Other packages need both the exact URI grant and the
        // package+certificate approval recorded by NextVRera.
        if (appContext.checkCallingPermission(READ_PERMISSION) ==
            PackageManager.PERMISSION_GRANTED
        ) return

        val uriPermission = appContext.checkUriPermission(
            uri,
            Binder.getCallingPid(),
            callingUid,
            Intent.FLAG_GRANT_READ_URI_PERMISSION
        )
        if (uriPermission != PackageManager.PERMISSION_GRANTED) {
            throw SecurityException("The calling app has no EndXR input read grant.")
        }

        val callerPackage = getCallingPackage() ?: run {
            val packages = appContext.packageManager.getPackagesForUid(callingUid).orEmpty()
            packages.singleOrNull() ?: throw SecurityException(
                "Cannot securely attribute input access from a shared or unknown UID."
            )
        }
        val manager = EndXrInputAccessManager(appContext)
        if (!manager.isPackageAuthorized(
                callerPackage,
                callingUid,
                requireRuntimeTelemetry = false
            )
        ) {
            throw SecurityException(
                "The calling package and signing certificate have no EndXR input consent."
            )
        }
    }

    override fun getType(uri: Uri): String? =
        if (uri.authority == AUTHORITY && uri.path == PATH) {
            "vnd.android.cursor.item/vnd.com.noyclic.questphonexr.endxrinput"
        } else {
            null
        }

    override fun insert(uri: Uri, values: ContentValues?): Uri? =
        throw UnsupportedOperationException("EndXR input snapshot is read-only.")

    override fun delete(uri: Uri, selection: String?, selectionArgs: Array<out String>?): Int =
        throw UnsupportedOperationException("EndXR input snapshot is read-only.")

    override fun update(
        uri: Uri,
        values: ContentValues?,
        selection: String?,
        selectionArgs: Array<out String>?
    ): Int = throw UnsupportedOperationException("EndXR input snapshot is read-only.")

    private fun Boolean.asInt(): Int = if (this) 1 else 0

    companion object {
        const val AUTHORITY = "com.noyclic.questphonexr.endxrinput"
        const val PATH = "/controller_state"
        const val CONTENT_URI = "content://$AUTHORITY$PATH"
        const val READ_PERMISSION = "com.noyclic.questphonexr.permission.READ_INPUT_SNAPSHOT"

        val COLUMNS = arrayOf(
            "sequence",
            "updated_at_elapsed_realtime_nanos",
            "stale",
            "left_active",
            "left_trigger",
            "left_grip",
            "left_stick_x",
            "left_stick_y",
            "left_buttons",
            "right_active",
            "right_trigger",
            "right_grip",
            "right_stick_x",
            "right_stick_y",
            "right_buttons",
            "head_orientation_active",
            "head_orientation_stale",
            "head_orientation_updated_at_elapsed_realtime_nanos",
            "head_orientation_x",
            "head_orientation_y",
            "head_orientation_z",
            "head_orientation_w",
            "hand_pose_stale",
            "hand_pose_updated_at_elapsed_realtime_nanos",
            "left_pose_active",
            "left_pose_x",
            "left_pose_y",
            "left_pose_z",
            "left_pose_qx",
            "left_pose_qy",
            "left_pose_qz",
            "left_pose_qw",
            "right_pose_active",
            "right_pose_x",
            "right_pose_y",
            "right_pose_z",
            "right_pose_qx",
            "right_pose_qy",
            "right_pose_qz",
            "right_pose_qw",
            "left_joints_active",
            "left_joints",
            "right_joints_active",
            "right_joints",
            "hand_pipeline_latency_ms",
            "analyzer_ingress_elapsed_realtime_nanos"
        )
    }
}
