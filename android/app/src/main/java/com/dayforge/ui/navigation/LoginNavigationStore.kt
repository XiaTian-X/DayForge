package com.dayforge.ui.navigation

import androidx.activity.ComponentActivity
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.remember
import androidx.lifecycle.ViewModel
import androidx.lifecycle.ViewModelProvider
import androidx.lifecycle.ViewModelStore
import com.dayforge.ui.screens.login.LoginScreen
import com.dayforge.ui.screens.login.LoginViewModel

/** A login may retire its own navigation graph while activating the new account.
 * Keep just that accepted transition. Business ViewModels stay with their original graph. */
internal class LoginNavigationStore : ViewModel() {
    private var store: ViewModelStore? = null
    private var model: LoginViewModel? = null
    private var lifetime: Long? = null
    private var attachment: Any? = null

    fun resumesLogin(): Boolean {
        val login = model ?: return false
        if (login.canResumeLoginTransition()) return true
        if (attachment == null && login.retainsLoginTransition) clear()
        return false
    }

    fun attach(activity: ComponentActivity, graphLifetime: Long?, page: Any): LoginViewModel {
        val current = model
        if (current != null && (lifetime == graphLifetime || current.canResumeLoginTransition())) {
            lifetime = graphLifetime
            attachment = page
            return current
        }
        clear()
        val newStore = ViewModelStore()
        store = newStore
        val provider = ViewModelProvider.create(newStore, activity.defaultViewModelProviderFactory,
            activity.defaultViewModelCreationExtras)
        val login = provider["com.dayforge.login.activation", LoginViewModel::class]
        model = login
        lifetime = graphLifetime
        attachment = page
        return login
    }

    fun owns(page: Any): Boolean = attachment === page

    fun detach(page: Any, rotating: Boolean) {
        if (!owns(page)) return
        attachment = null
        if (!rotating && !resumesLogin()) clear()
    }

    fun finish(page: Any) {
        if (owns(page)) clear()
    }

    private fun clear() {
        attachment = null
        model = null
        lifetime = null
        store?.clear()
        store = null
    }

    override fun onCleared() = clear()
}

@Composable
internal fun OwnedLoginScreen(
    activity: ComponentActivity,
    store: LoginNavigationStore,
    permit: com.dayforge.domain.service.ReplicaDisplayPermit? = null,
    isCurrentPage: () -> Boolean,
    onSuccess: () -> Unit
) {
    val page = remember { Any() }
    val login = remember(page) { store.attach(activity, permit?.lifetime, page) }
    DisposableEffect(page) {
        onDispose {
            when {
                activity.isChangingConfigurations && permit?.canRender() != false -> store.detach(page, rotating = true)
                permit != null && !permit.canRender() -> store.detach(page, rotating = false)
                else -> store.finish(page)
            }
        }
    }
    LoginScreen(viewModel = login, onLoginSuccess = {
        if (isCurrentPage() && store.owns(page) && permit?.canRender() != false) {
            onSuccess()
            store.finish(page)
            true
        } else false
    })
}
