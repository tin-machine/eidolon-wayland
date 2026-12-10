package io.github.tinmachine.eidolon

/** Import the old slots once. Endpoint bindings remain valid for existing AppRefs. */
internal fun migrateRegisteredConnections(
    paired: Boolean, primary: ConnectionProfileV2.Value?, additional: List<LauncherConnection>, startupKeys: Set<String>,
): List<LauncherConnection> = buildList {
    if (primary != null) add(LauncherConnection.LocalProfile(LauncherSource.UBUNTU, primary.displayName,
        "ubuntu:${primary.binding()}" in startupKeys))
    if (paired) add(LauncherConnection.LocalProfile(LauncherSource.TERMUX, LauncherSource.TERMUX.title,
        LauncherSource.TERMUX.profile in startupKeys))
    additional.forEach { add(it.updated(startup = it is LauncherConnection.Linux && it.id in startupKeys)) }
}

internal fun LauncherSource.connectionMethod() = when {
    this == LauncherSource.TERMUX -> "Quest 内の Termux"
    linux -> "Linux / SSH"
    else -> "Windows / RDP"
}
