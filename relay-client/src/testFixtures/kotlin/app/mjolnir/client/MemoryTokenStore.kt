package app.mjolnir.client

/** A [TokenStore] in memory, for tests: [token] and [deviceId] as saved. */
class MemoryTokenStore(@Volatile var token: String? = null, @Volatile var deviceId: String? = null) : TokenStore {
    override fun token(): String? = token
    override fun save(deviceId: String, token: String?) {
        this.deviceId = deviceId
        if (token != null) this.token = token
    }
    override fun clear() { token = null }
    override fun deviceId(): String? = deviceId
}
