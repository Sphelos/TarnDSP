package me.timschneeberger.rootlessjamesdsp.session.shared

import android.content.Context
import android.os.Process.myUid
import me.timschneeberger.rootlessjamesdsp.model.AudioSessionDumpEntry
import me.timschneeberger.rootlessjamesdsp.model.IEffectSession
import me.timschneeberger.rootlessjamesdsp.session.dump.data.ISessionInfoDump
import timber.log.Timber

abstract class BaseSessionDatabase(protected val context: Context) {

    protected val sessionLock = Any()
    val sessionList = hashMapOf<Int, IEffectSession>()
    @Volatile
    private var isDisposing = false
    private val changeCallbacks = mutableListOf<OnSessionChangeListener>()
    private var excludedUids = arrayOf<Int>()
    private var whitelistMode = false
    private var allowedUids = arrayOf<Int>()

    fun isUidCurrentlyAllowed(uid: Int): Boolean = synchronized(sessionLock) {
        isUidAllowedLocked(uid)
    }

    private fun isUidAllowedLocked(uid: Int): Boolean {
        return if (whitelistMode) {
            allowedUids.contains(uid)
        } else {
            !excludedUids.contains(uid)
        }
    }

    private fun notifySessionChanged() {
        val (snapshot, callbacks) = synchronized(sessionLock) {
            HashMap(sessionList) to changeCallbacks.toList()
        }
        callbacks.forEach { it.onSessionChanged(snapshot) }
    }

    protected open val excludedPackages = arrayOf(
        context.packageName
    )
    protected abstract fun shouldAcceptSessionDump(id: Int, session: AudioSessionDumpEntry): Boolean
    protected abstract fun shouldAddSession(id: Int, uid: Int, packageName: String): Boolean
    protected abstract fun createSession(id: Int, uid: Int, packageName: String): IEffectSession?
    protected abstract fun onSessionRemoved(item: IEffectSession)

    fun destroy()
    {
        isDisposing = true
        clearSessions()
    }

    fun clearSessions(){
        val removed = synchronized(sessionLock) {
            val copy = sessionList.values.toList()
            sessionList.clear()
            copy
        }
        removed.forEach { session -> onSessionRemoved(session) }
    }

    fun update(dump: ISessionInfoDump)
    {
        if(isDisposing) {
            Timber.d("update: SessionDatabase is disposing; ignoring dump")
            return
        }

        val (removedSessions, addedSessions) = synchronized(sessionLock) {
            val removed = sessionList.filter { !dump.sessions.contains(it.key) }.keys.toList()
            val added = dump.sessions.filter {
                !sessionList.contains(it.key) && isUidAllowedLocked(it.value.uid)
            }
            removed to added
        }

        addedSessions.forEach next@ {
            val sid = it.key
            val data = it.value
            val name = context.packageManager.getNameForUid(it.value.uid)
            if (data.uid == myUid() || excludedPackages.contains(name)) {
                Timber.d("Skipped session $sid due to package name $name ($data)")
                return@next
            }
            if (sid == 0) {
                Timber.w("Session 0 skipped ($data)")
                return@next
            }

            if(shouldAcceptSessionDump(sid, data)) {
                addSession(sid, data.uid, data.packageName)
            }
        }

        removedSessions.forEach { removeSession(it) }
    }

    fun addSession(sid: Int, uid: Int, packageName: String, replace: Boolean = false){
        if(!shouldAddSession(sid, uid, packageName)) {
            return
        }

        val allowed = synchronized(sessionLock) {
            isUidAllowedLocked(uid)
        }
        if(!allowed) {
            Timber.d("Rejected session $sid from filtered uid $uid ($packageName)")
            return
        }

        if(replace) {
            // Remove old sessions from package
            val oldKeys = synchronized(sessionLock) {
                sessionList
                    .filter { it.value.packageName == packageName }
                    .keys
                    .toList()
            }
            oldKeys.forEach(::removeSession)
            notifySessionChanged()
        }

        Timber.d("Found new session: sid=$sid; $packageName")
        val created = createSession(sid, uid, packageName) ?: return
        synchronized(sessionLock) {
            if (isDisposing || !isUidAllowedLocked(uid)) {
                onSessionRemoved(created)
                return
            }
            sessionList[sid] = created
        }
        Timber.d("Successfully added session $sid")

        notifySessionChanged()
    }

    fun removeSession(sid: Int) {
        val removed = synchronized(sessionLock) {
            sessionList.remove(sid)
        } ?: return
        Timber.d("Removed session: session ${sid}; data: $removed")
        onSessionRemoved(removed)
        notifySessionChanged()
    }

    fun setExcludedUids(uids: Array<Int>) {
        setAppFilter(whitelist = false, uids = uids)
    }

    fun setAppFilter(whitelist: Boolean, uids: Array<Int>) {
        val disallowedSessions = synchronized(sessionLock) {
            whitelistMode = whitelist
            if (whitelist) {
                allowedUids = uids
                excludedUids = emptyArray()
            } else {
                excludedUids = uids
                allowedUids = emptyArray()
            }

            val disallowed = sessionList.filter { !isUidAllowedLocked(it.value.uid) }
            disallowed.keys.forEach { sid -> sessionList.remove(sid) }
            disallowed.values.toList()
        }
        disallowedSessions.forEach { session -> onSessionRemoved(session) }
        if(disallowedSessions.isNotEmpty())
            notifySessionChanged()
    }

    fun registerOnSessionChangeListener(changeListener: OnSessionChangeListener) {
        val snapshot = synchronized(sessionLock) {
            changeCallbacks.add(changeListener)
            HashMap(sessionList)
        }
        changeListener.onSessionChanged(snapshot)
    }

    fun unregisterOnSessionChangeListener(changeListener: OnSessionChangeListener) {
        synchronized(sessionLock) {
            changeCallbacks.remove(changeListener)
        }
    }

    interface OnSessionChangeListener {
        fun onSessionChanged(sessionList: HashMap<Int, IEffectSession>)
    }
}