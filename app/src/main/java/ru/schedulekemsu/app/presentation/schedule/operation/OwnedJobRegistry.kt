package ru.schedulekemsu.app.presentation.schedule.operation

import kotlinx.coroutines.Job

/** Registration and release are serialized. Only the exact entry can release its indicator. */
internal class OwnedJobRegistry<Key> {
  private class Entry(val token: Any, val job: Job)

  private val entries = mutableMapOf<Key, Entry>()

  /** The caller cancels displaced jobs and starts the lazy replacement outside this monitor. */
  @Synchronized
  fun register(
    key: Key,
    token: Any,
    job: Job,
    onRegistered: () -> Unit = {},
    onReleased: () -> Unit,
  ): Job? {
    val entry = Entry(token, job)
    val previous = entries.put(key, entry)
    onRegistered()
    job.invokeOnCompletion {
      synchronized(this) {
        if (entries[key] === entry) {
          entries.remove(key)
          onReleased()
        }
      }
    }
    return previous?.job
  }

  @Synchronized
  fun isOwner(key: Key, token: Any): Boolean = entries[key]?.token === token

  @Synchronized
  fun contains(key: Key): Boolean = key in entries

  @Synchronized
  fun job(key: Key): Job? = entries[key]?.job

  @Synchronized
  fun keys(): Set<Key> = entries.keys.toSet()

  @Synchronized
  fun clear(matches: (Key) -> Boolean = { true }): List<Job> {
    val removed = entries.keys.filter(matches)
    return removed.map { key -> entries.remove(key)!!.job }
  }
}
