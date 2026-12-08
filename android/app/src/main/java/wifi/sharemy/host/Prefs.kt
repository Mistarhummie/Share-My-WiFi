package wifi.sharemy.host

import android.content.Context

/** App-private settings. The host token lives in the app's sandbox and is never shown or exported. */
class Prefs(context: Context) {
    private val sp = context.getSharedPreferences("sharemywifi", Context.MODE_PRIVATE)

    var token: String?
        get() = sp.getString("token", null)
        set(v) = sp.edit().putString("token", v).apply()

    var hostName: String
        get() = sp.getString("hostName", "") ?: ""
        set(v) = sp.edit().putString("hostName", v).apply()

    /** Stop sharing when the battery drops to this level and the phone isn't charging. */
    var batteryCutoffPercent: Int
        get() = sp.getInt("batteryCutoff", 20)
        set(v) = sp.edit().putInt("batteryCutoff", v.coerceIn(5, 90)).apply()

    /** Stop sharing once guests have used this much in one session. Null means no cap. */
    var sessionCapMb: Int?
        get() = sp.getInt("sessionCapMb", 0).takeIf { it > 0 }
        set(v) = sp.edit().putInt("sessionCapMb", v ?: 0).apply()
}
