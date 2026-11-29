package app.mjolnir.desktop

import app.mjolnir.client.JsonFileStore
import app.mjolnir.client.RelayApi
import app.mjolnir.protocol.DeviceKind

/*
 * Device mode only: a relay from before accounts, where a PC registers itself and pairs. On an accounts relay a device
 * gets its token by creating an account or signing in (AccountController), and never registers.
 *
 * [update] writes the config; the app passes its own, which re-reads it into memory under the settings lock (C16).
 */

suspend fun ensureRegistered(
    store: JsonFileStore<DesktopConfig>, api: RelayApi,
    update: ((DesktopConfig) -> DesktopConfig) -> DesktopConfig = store::update,
): DesktopConfig {
    val config = store.read()
    if (config.token != null && config.deviceId != null) return config
    val r = api.register(config.deviceName, DeviceKind.PC)
    return update { it.copy(deviceId = r.deviceId, token = r.token) }
}

/** Forgets this device's identity and pairing, then registers anew. */
suspend fun reRegister(
    store: JsonFileStore<DesktopConfig>, api: RelayApi,
    update: ((DesktopConfig) -> DesktopConfig) -> DesktopConfig = store::update,
): DesktopConfig {
    update { it.copy(token = null, deviceId = null, lastPhoneId = null, lastSpaceId = null) }
    return ensureRegistered(store, api, update)
}
