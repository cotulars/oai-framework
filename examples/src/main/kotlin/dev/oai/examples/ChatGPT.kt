package dev.oai.examples

import dev.oai.client.ApiException
import dev.oai.client.OpenAIException
import dev.oai.client.ResponsesEvent
import dev.oai.client.chatgpt.*
import java.io.IOException
import java.nio.file.Path

private fun ask(question: String): String? {
    print(question + " ")
    System.out.flush()
    return readlnOrNull()?.trim()?.takeIf(String::isNotEmpty)
}

private fun ChatGPTAccount.label(): String {
    val user = email?.takeIf { emailVerified } ?: name ?: "ChatGPT"
    return "$user ($clientId)".filterNot(Char::isISOControl)
}

private suspend fun selectAccount(login: ChatGPTLogin): ChatGPTSession? {
    val accounts = login.accounts()
    accounts.forEachIndexed { index, account ->
        val status = if (account.signedIn) "saved" else "signed out"
        println("${index + 1}. ${account.label()} · $status")
    }
    println("Enter new to sign in with ChatGPT, or leave blank to exit.")
    val choice = ask(if (accounts.isEmpty()) "Choice" else "Account number or new") ?: return null
    if (choice == "new") return login.signIn()
    val selected = choice.toIntOrNull()?.let { accounts.getOrNull(it - 1) } ?: return null
    if (!selected.signedIn) return login.signIn(selected)
    return when (ask("Enter use, sign-in, or sign-out for ${selected.label()}")) {
        "use" -> login.resume(selected)
        "sign-in" -> login.signIn(selected)
        "sign-out" -> {
            when (login.signOut(selected)) {
                ChatGPTSignOut.REVOKED -> println("Signed out. OpenAI confirmed revocation.")
                else -> println("Signed out locally. Remote revocation was not confirmed. Check ChatGPT settings.")
            }
            null
        }
        else -> null
    }
}

private suspend fun sendPrompt(login: ChatGPTLogin, selected: ChatGPTSession) {
    println("Active account: ${selected.account.label()}")
    val session = if (selected.account.planEnabled) selected else {
        println("This account is signed in without plan access.")
        if (ask("Enter enable to request plan access in the browser, or leave blank to exit.") != "enable") return
        login.signIn(selected.account, requestConsent = true)
    }
    if (!session.account.planEnabled) {
        println("Plan access remains disabled.")
        return
    }
    println("Using ChatGPT plan · Manage usage: ${ChatGPTSession.MANAGE_USAGE_URL}")
    val models = session.models()
    if (models.isEmpty()) {
        println("No visible models for this account.")
        return
    }
    models.forEachIndexed { index, model ->
        println("${index + 1}. ${model.displayName.filterNot(Char::isISOControl)}")
    }
    val index = ask("Model number")?.toIntOrNull() ?: return
    val model = models.getOrNull(index - 1) ?: return
    val prompt = ask("Prompt (blank to exit)") ?: return
    if (ask("Enter send to use this account's plan or credits for one request.") != "send") return
    session.stream(model.slug, prompt).collect { event ->
        if (event is ResponsesEvent.TextDelta) print(event.delta)
    }
    println()
}

private fun requestFailed(code: String?, requestId: String?) {
    if (code == "subscription_sharing_usage_limit_exceeded") {
        println("Usage limit reached. Manage usage: ${ChatGPTSession.MANAGE_USAGE_URL}")
    } else {
        println("Request did not complete. Code: ${code ?: "unknown"}. Request ID: ${requestId ?: "unavailable"}.")
    }
}

suspend fun main() {
    val directory = Path.of(System.getProperty("user.home"), ".config", "oai-framework-example")
    try {
        ChatGPTLogin("oai-framework example", directory).use { login ->
            selectAccount(login)?.let { sendPrompt(login, it) }
        }
    } catch (error: ChatGPTAuthException) {
        println("Sign-in error: ${error.code}. Select the account and sign in again if needed.")
    } catch (error: ApiException) {
        requestFailed(error.code, error.requestId)
    } catch (error: ChatGPTStreamException) {
        requestFailed(error.code ?: error.type, error.requestId)
    } catch (_: OpenAIException) {
        println("Could not connect to OpenAI.")
    } catch (_: IOException) {
        println("Check your network connection and private storage directory.")
    }
}
