package cc.noharry.agent.appserver.memory

import android.content.Context

internal fun UserMemoryToolProvider(
    context: Context,
    page: String? = UserMemoryStore.page,
): UserMemoryToolProvider {
    val app = context.applicationContext ?: context
    return UserMemoryToolProvider(
        enabled = { userMemoryEnabled(app) },
        memoryPage = page,
        write = { change -> UserMemoryStore.write(app, change) },
    )
}

internal fun UserMemoryContextContributor(context: Context): UserMemoryContextContributor {
    val app = context.applicationContext ?: context
    return UserMemoryContextContributor { UserMemoryStore.inUse(app) }
}
