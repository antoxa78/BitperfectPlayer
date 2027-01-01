package com.antoxa78.bitperfectplayer

import android.content.SharedPreferences

/** In-memory SharedPreferences with per-key write accounting for JVM tests. */
internal class FakeSharedPreferences : SharedPreferences {
    private val values = linkedMapOf<String, Any?>()
    val writes = mutableMapOf<String, Int>()
    var commits = 0
        private set
    var applies = 0
        private set

    @Synchronized override fun getAll(): MutableMap<String, *> = LinkedHashMap(values)
    @Synchronized override fun getString(key: String, defValue: String?): String? =
        values[key] as? String ?: defValue
    @Synchronized override fun getStringSet(key: String, defValues: MutableSet<String>?): MutableSet<String>? {
        @Suppress("UNCHECKED_CAST")
        return (values[key] as? Set<String>)?.toMutableSet() ?: defValues
    }
    @Synchronized override fun getInt(key: String, defValue: Int): Int = values[key] as? Int ?: defValue
    @Synchronized override fun getLong(key: String, defValue: Long): Long = values[key] as? Long ?: defValue
    @Synchronized override fun getFloat(key: String, defValue: Float): Float = values[key] as? Float ?: defValue
    @Synchronized override fun getBoolean(key: String, defValue: Boolean): Boolean =
        values[key] as? Boolean ?: defValue
    @Synchronized override fun contains(key: String): Boolean = values.containsKey(key)
    override fun edit(): SharedPreferences.Editor = Editor()
    override fun registerOnSharedPreferenceChangeListener(listener: SharedPreferences.OnSharedPreferenceChangeListener?) {}
    override fun unregisterOnSharedPreferenceChangeListener(listener: SharedPreferences.OnSharedPreferenceChangeListener?) {}

    private inner class Editor : SharedPreferences.Editor {
        private val pending = linkedMapOf<String, Any?>()
        private val removed = mutableSetOf<String>()
        private var clear = false

        override fun putString(key: String, value: String?): SharedPreferences.Editor {
            pending[key] = value; removed.remove(key); return this
        }
        override fun putStringSet(key: String, values: MutableSet<String>?): SharedPreferences.Editor {
            pending[key] = values?.toSet(); removed.remove(key); return this
        }
        override fun putInt(key: String, value: Int) = put(key, value)
        override fun putLong(key: String, value: Long) = put(key, value)
        override fun putFloat(key: String, value: Float) = put(key, value)
        override fun putBoolean(key: String, value: Boolean) = put(key, value)
        private fun put(key: String, value: Any): SharedPreferences.Editor {
            pending[key] = value; removed.remove(key); return this
        }
        override fun remove(key: String): SharedPreferences.Editor {
            pending.remove(key); removed.add(key); return this
        }
        override fun clear(): SharedPreferences.Editor {
            pending.clear(); removed.clear(); clear = true; return this
        }
        override fun commit(): Boolean {
            applyChanges(commit = true)
            return true
        }
        override fun apply() {
            applyChanges(commit = false)
        }
        private fun applyChanges(commit: Boolean) {
            synchronized(this@FakeSharedPreferences) {
                if (clear) values.clear()
                for (key in removed) values.remove(key)
                for ((key, value) in pending) {
                    values[key] = value
                    writes[key] = (writes[key] ?: 0) + 1
                }
                if (commit) commits++ else applies++
            }
        }
    }
}
