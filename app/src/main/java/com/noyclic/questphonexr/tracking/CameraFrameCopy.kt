package com.noyclic.questphonexr.tracking

/** Copy borrowed camera bytes into caller-owned storage before releasing the image lease. */
internal inline fun <T> copyAndReleaseCameraFrame(release: () -> Unit, copy: () -> T): T =
    try {
        copy()
    } finally {
        release()
    }
