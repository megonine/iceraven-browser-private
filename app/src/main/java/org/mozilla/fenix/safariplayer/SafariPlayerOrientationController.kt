/* This Source Code Form is subject to the terms of the Mozilla Public
 * License, v. 2.0. If a copy of the MPL was not distributed with this
 * file, You can obtain one at http://mozilla.org/MPL/2.0/. */

@file:Suppress("unused")

package org.mozilla.fenix.safariplayer

import android.app.Activity
import android.content.pm.ActivityInfo
import android.content.res.Configuration
import mozilla.components.support.base.log.logger.Logger

/**
 * Controls the manual orientation lock of the Safari fullscreen player.
 *
 * The rotate button toggles the activity's requested orientation between
 * landscape and portrait. While a lock is active the sensor no longer rotates
 * the player: physically flipping the device is ignored until the user presses
 * the rotate button again (which switches to the other orientation) or until
 * the player is closed, at which point the previous orientation request is
 * restored.
 *
 * State is held in this object (instead of the fragment) so that it survives
 * the activity recreation triggered by the orientation change itself.
 */
object SafariPlayerOrientationController {

    private val logger = Logger("SafariPlayerOrientation")

    /** The requested orientation we applied, or null when unlocked. */
    private var lockedOrientation: Int? = null

    /** The requested orientation the activity had before we locked it. */
    private var previousOrientation: Int? = null

    /** Returns true while a manual orientation lock is active. */
    fun isLocked(): Boolean = lockedOrientation != null

    /**
     * Toggles the manual orientation lock between landscape and portrait.
     *
     * Implemented with the Activity API: `requestedOrientation` overrides the
     * sensor so the player no longer follows device rotation. Exceptions are
     * caught (e.g. activities that do not allow orientation changes) and the
     * lock is left disabled as a graceful fallback.
     *
     * @return true when the orientation lock was applied, false otherwise so
     *   callers can surface a visible fallback message instead of failing
     *   silently.
     */
    fun toggle(activity: Activity?): Boolean {
        val hostActivity = activity ?: return false
        val isLandscape =
            hostActivity.resources.configuration.orientation == Configuration.ORIENTATION_LANDSCAPE
        val target =
            if (isLandscape) {
                ActivityInfo.SCREEN_ORIENTATION_PORTRAIT
            } else {
                ActivityInfo.SCREEN_ORIENTATION_LANDSCAPE
            }
        return try {
            if (previousOrientation == null) {
                previousOrientation = hostActivity.requestedOrientation
            }
            hostActivity.requestedOrientation = target
            lockedOrientation = target
            true
        } catch (throwable: Throwable) {
            logger.warn("Unable to lock the screen orientation", throwable)
            lockedOrientation = null
            previousOrientation = null
            false
        }
    }

    /**
     * Releases the manual orientation lock and restores the orientation the
     * activity requested before the player locked it.
     */
    fun restore(activity: Activity?) {
        val previous = previousOrientation ?: return
        previousOrientation = null
        lockedOrientation = null
        val hostActivity = activity ?: return
        try {
            hostActivity.requestedOrientation = previous
        } catch (throwable: Throwable) {
            logger.warn("Unable to restore the screen orientation", throwable)
        }
    }
}
