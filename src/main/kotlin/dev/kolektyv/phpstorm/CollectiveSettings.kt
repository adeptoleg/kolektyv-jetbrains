package dev.kolektyv.phpstorm

import com.intellij.credentialStore.CredentialAttributes
import com.intellij.credentialStore.generateServiceName
import com.intellij.ide.passwordSafe.PasswordSafe
import com.intellij.openapi.application.ApplicationManager
import com.intellij.openapi.components.PersistentStateComponent
import com.intellij.openapi.components.State
import com.intellij.openapi.components.Storage
import java.util.concurrent.ConcurrentHashMap

/**
 * Application-level settings. Only the server URL is stored here (file `kolektyv.xml`).
 * The token is NOT a field of [State]: it lives only in [CollectiveToken] (PasswordSafe).
 */
@State(name = "KolektyvSettings", storages = [Storage("kolektyv.xml")])
class CollectiveSettings : PersistentStateComponent<CollectiveSettings.State> {
    class State {
        var serverUrl: String = DEFAULT_URL
        /** Connected with «Підключити до застосунку»: follow the app's connect file (new port / token). */
        var followApp: Boolean = false
        /** UI language: a code of [I18n.LANGUAGES] or [I18n.AUTO] (the system language). */
        var language: String = I18n.AUTO
        /** What the tab «Planning» shows of the plan: an id of [RoadmapFilter]. */
        var planFilter: String = RoadmapFilter.ALL.id
        /** In what order, and what else it filters by: ids of [PlanOrder], [PlanBenefit] and [PlanPeriod]. */
        var planOrder: String = PlanOrder.PLAN.id
        var planBenefit: String = PlanBenefit.ANY.id
        var planPeriod: String = PlanPeriod.ANY.id
        /** Who answers in the tab «Consultant»: an [IdeAgent.id], or empty — the Collective. */
        var consultant: String = ""
    }

    private var state = State()

    override fun getState(): State = state

    override fun loadState(state: State) {
        this.state = state
    }

    var serverUrl: String
        get() = state.serverUrl.ifBlank { DEFAULT_URL }
        set(value) {
            state.serverUrl = value.trim().ifBlank { DEFAULT_URL }
        }

    var followApp: Boolean
        get() = state.followApp
        set(value) {
            state.followApp = value
        }

    var language: String
        get() = state.language.takeIf { it == I18n.AUTO || I18n.supported(it) } ?: I18n.AUTO
        set(value) {
            state.language = value.takeIf { it == I18n.AUTO || I18n.supported(it) } ?: I18n.AUTO
        }

    var planFilter: RoadmapFilter
        get() = RoadmapFilter.of(state.planFilter)
        set(value) {
            state.planFilter = value.id
        }

    var planOrder: PlanOrder
        get() = PlanOrder.of(state.planOrder)
        set(value) {
            state.planOrder = value.id
        }

    var planBenefit: PlanBenefit
        get() = PlanBenefit.of(state.planBenefit)
        set(value) {
            state.planBenefit = value.id
        }

    var planPeriod: PlanPeriod
        get() = PlanPeriod.of(state.planPeriod)
        set(value) {
            state.planPeriod = value.id
        }

    var consultant: String
        get() = state.consultant
        set(value) {
            state.consultant = value
        }

    companion object {
        const val DEFAULT_URL = "http://127.0.0.1:18200"

        fun getInstance(): CollectiveSettings =
            ApplicationManager.getApplication().getService(CollectiveSettings::class.java)
    }
}

/**
 * API tokens in PasswordSafe, one entry per server origin ([ServerOrigin]): the token of server A is never
 * returned for server B. PasswordSafe can block: call [get] and [set] off the EDT.
 */
object CollectiveToken {
    /** Cache by origin; an empty string means "no token stored". */
    private val cache = ConcurrentHashMap<String, String>()

    private fun attributes(origin: String) = CredentialAttributes(generateServiceName("Kolektyv", "api-token $origin"))

    /** Token of the current server URL of [CollectiveSettings]. */
    fun get(): String? = get(CollectiveSettings.getInstance().serverUrl)

    /** Token saved for the origin of [serverUrl]; null for an invalid URL or when no token is saved. */
    fun get(serverUrl: String): String? {
        val origin = ServerOrigin.of(serverUrl) ?: return null
        val value = cache.getOrPut(origin) { PasswordSafe.instance.getPassword(attributes(origin)) ?: "" }
        return value.ifEmpty { null }
    }

    /** Stores [token] for the origin of [serverUrl]; a null or blank token removes it. */
    fun set(serverUrl: String, token: String?) {
        val origin = ServerOrigin.of(serverUrl) ?: throw IllegalArgumentException(I18n.message("settings.bad_url"))
        val value = token?.trim()?.takeIf { it.isNotEmpty() }
        PasswordSafe.instance.setPassword(attributes(origin), value)
        cache[origin] = value ?: ""
    }
}

/** Builds the API client from the settings and the token of the same origin. Call it off the EDT (PasswordSafe). */
fun collectiveApiFromSettings(): CollectiveApi {
    val url = CollectiveSettings.getInstance().serverUrl
    return CollectiveApi(url, CollectiveToken.get(url))
}
