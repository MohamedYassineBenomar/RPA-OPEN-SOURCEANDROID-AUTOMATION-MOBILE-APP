package com.rpa.console

import android.app.NotificationManager
import android.app.NotificationManager.Policy
import android.content.Context
import android.os.Build
import android.util.Log

/**
 * Keeps notifications, calls and alarms from interrupting a running script, with Android's own
 * Do Not Disturb: nothing gets through but media sound (the game's own), and nothing shows: no
 * pop-up at the top of the screen, no icon in the status bar, nothing in the notification shade,
 * no full-screen call or alarm. Notifications that come meanwhile are kept, and show once the
 * script ends.
 *
 * The phone's own Do Not Disturb setting is noted before the script starts and put back when it
 * ends. The note is kept on disk: if the app is closed while a script runs (Xiaomi closes it from
 * Recent apps), the setting is put back the next time the app or Touch control starts.
 *
 * Needs Do Not Disturb access, which the user gives on Android's settings page for it.
 */
object NotificationBlock {
    private const val TAG = "RpaQuiet"
    private const val PREFS = "notification_block"
    private const val KEY_ACTIVE = "active"
    private const val KEY_FILTER = "filter"
    private const val KEY_CATEGORIES = "categories"
    private const val KEY_CALLS = "calls"
    private const val KEY_MESSAGES = "messages"
    private const val KEY_EFFECTS = "effects"
    private const val KEY_CONVERSATIONS = "conversations"

    enum class Start { BLOCKED, NO_ACCESS, FAILED }

    /** True while a script of this process has Do Not Disturb on (a note on disk without it is left over). */
    private var blockingHere = false

    private fun manager(context: Context): NotificationManager =
        context.getSystemService(NotificationManager::class.java)

    private fun prefs(context: Context) = context.applicationContext.getSharedPreferences(PREFS, Context.MODE_PRIVATE)

    /** Has the user given RPA Console Do Not Disturb access? */
    fun hasAccess(context: Context): Boolean = try {
        manager(context).isNotificationPolicyAccessGranted
    } catch (e: RuntimeException) {
        false
    }

    /** A script starts: Do Not Disturb on, the phone's own setting noted first. */
    @Synchronized
    fun begin(context: Context): Start {
        if (!hasAccess(context)) return Start.NO_ACCESS
        val nm = manager(context)
        val prefs = prefs(context)
        return try {
            // A note left from a run that was cut short is the phone's own setting: it is kept.
            if (!prefs.getBoolean(KEY_ACTIVE, false)) {
                val own = nm.notificationPolicy
                prefs.edit()
                    .putInt(KEY_FILTER, nm.currentInterruptionFilter)
                    .putInt(KEY_CATEGORIES, own.priorityCategories)
                    .putInt(KEY_CALLS, own.priorityCallSenders)
                    .putInt(KEY_MESSAGES, own.priorityMessageSenders)
                    .putInt(KEY_EFFECTS, own.suppressedVisualEffects)
                    .putInt(KEY_CONVERSATIONS, if (Build.VERSION.SDK_INT >= 30) own.priorityConversationSenders else -1)
                    .putBoolean(KEY_ACTIVE, true)
                    .commit()
            }
            blockingHere = true
            nm.notificationPolicy = blockPolicy()
            nm.setInterruptionFilter(NotificationManager.INTERRUPTION_FILTER_PRIORITY)
            Log.i(TAG, "Do Not Disturb on for the script")
            Start.BLOCKED
        } catch (e: RuntimeException) {
            Log.w(TAG, "could not turn Do Not Disturb on", e)
            putBack(context)
            Start.FAILED
        }
    }

    /** The script has ended: the phone's own setting back. True if it was put back. */
    @Synchronized
    fun end(context: Context): Boolean {
        if (!blockingHere && !prefs(context).getBoolean(KEY_ACTIVE, false)) return false
        return putBack(context)
    }

    /**
     * Puts the phone's own setting back if a script was cut short while it had Do Not Disturb on
     * (the app was closed, the phone restarted). Cheap: called whenever the app starts.
     */
    @Synchronized
    fun restoreLeftover(context: Context) {
        if (blockingHere || !prefs(context).getBoolean(KEY_ACTIVE, false)) return
        Log.i(TAG, "a run was cut short with Do Not Disturb on: putting the phone's own setting back")
        putBack(context)
    }

    /**
     * Puts the noted setting back, unless Do Not Disturb no longer looks like the script's (the user
     * has changed it since): then it is left as the user made it. The note is dropped either way.
     */
    private fun putBack(context: Context): Boolean {
        blockingHere = false
        val prefs = prefs(context)
        var done = false
        try {
            if (prefs.getBoolean(KEY_ACTIVE, false) && hasAccess(context)) {
                val nm = manager(context)
                if (isOurs(nm)) {
                    val conversations = prefs.getInt(KEY_CONVERSATIONS, -1)
                    val categories = prefs.getInt(KEY_CATEGORIES, 0)
                    val calls = prefs.getInt(KEY_CALLS, 0)
                    val messages = prefs.getInt(KEY_MESSAGES, 0)
                    val effects = prefs.getInt(KEY_EFFECTS, 0)
                    nm.notificationPolicy = if (Build.VERSION.SDK_INT >= 30 && conversations >= 0) {
                        Policy(categories, calls, messages, effects, conversations)
                    } else {
                        Policy(categories, calls, messages, effects)
                    }
                    val filter = prefs.getInt(KEY_FILTER, NotificationManager.INTERRUPTION_FILTER_ALL)
                    nm.setInterruptionFilter(
                        if (filter == NotificationManager.INTERRUPTION_FILTER_UNKNOWN) NotificationManager.INTERRUPTION_FILTER_ALL
                        else filter
                    )
                    done = true
                    Log.i(TAG, "Do Not Disturb back as it was (filter $filter)")
                } else {
                    Log.i(TAG, "Do Not Disturb was changed meanwhile: left as it is")
                }
            }
        } catch (e: RuntimeException) {
            Log.w(TAG, "could not put Do Not Disturb back", e)
        }
        prefs.edit().putBoolean(KEY_ACTIVE, false).commit()
        return done
    }

    /** Is Do Not Disturb on as [begin] put it? */
    private fun isOurs(nm: NotificationManager): Boolean {
        if (nm.currentInterruptionFilter != NotificationManager.INTERRUPTION_FILTER_PRIORITY) return false
        val p = nm.notificationPolicy
        return (p.priorityCategories and ALLOWED.inv() and CONVERSATIONS.inv()) == 0 &&
            (p.suppressedVisualEffects and SIGNATURE) == SIGNATURE
    }

    /** What lets media through and hides everything else. */
    private fun blockPolicy(): Policy =
        if (Build.VERSION.SDK_INT >= 30) {
            Policy(ALLOWED, Policy.PRIORITY_SENDERS_ANY, Policy.PRIORITY_SENDERS_ANY, HIDDEN, Policy.CONVERSATION_SENDERS_NONE)
        } else {
            Policy(ALLOWED, Policy.PRIORITY_SENDERS_ANY, Policy.PRIORITY_SENDERS_ANY, HIDDEN)
        }

    /** Media sound gets through (the game's own); before Android 9 Do Not Disturb left it alone anyway. */
    private val ALLOWED = if (Build.VERSION.SDK_INT >= 28) Policy.PRIORITY_CATEGORY_MEDIA else 0

    private val CONVERSATIONS = if (Build.VERSION.SDK_INT >= 30) Policy.PRIORITY_CATEGORY_CONVERSATIONS else 0

    /** Everything a notification can show, hidden. */
    @Suppress("DEPRECATION")
    private val HIDDEN = if (Build.VERSION.SDK_INT >= 28) {
        Policy.SUPPRESSED_EFFECT_FULL_SCREEN_INTENT or Policy.SUPPRESSED_EFFECT_LIGHTS or
            Policy.SUPPRESSED_EFFECT_PEEK or Policy.SUPPRESSED_EFFECT_STATUS_BAR or Policy.SUPPRESSED_EFFECT_BADGE or
            Policy.SUPPRESSED_EFFECT_AMBIENT or Policy.SUPPRESSED_EFFECT_NOTIFICATION_LIST
    } else {
        Policy.SUPPRESSED_EFFECT_SCREEN_ON or Policy.SUPPRESSED_EFFECT_SCREEN_OFF
    }

    /** Hidden effects that tell [blockPolicy] from a setting of the user's own. */
    @Suppress("DEPRECATION")
    private val SIGNATURE = if (Build.VERSION.SDK_INT >= 28) {
        Policy.SUPPRESSED_EFFECT_PEEK or Policy.SUPPRESSED_EFFECT_NOTIFICATION_LIST
    } else {
        Policy.SUPPRESSED_EFFECT_SCREEN_ON
    }
}
