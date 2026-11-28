package com.sihoo.blendermcp

/** A null baseline means the saved file could not be read and must not be silently overwritten. */
class SceneChanges(var saved: Scene?) {
    fun dirty(current: Scene) = saved?.let { current !== it && current != it } ?: true
}
