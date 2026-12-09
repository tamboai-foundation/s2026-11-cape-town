package ai.tambo.foundation.ngoma

import io.flutter.embedding.android.FlutterFragmentActivity
import io.flutter.embedding.engine.FlutterEngine

class MainActivity : FlutterFragmentActivity() {
    private var accountHandler: AccountChannelHandler? = null
    private var messagingHandler: MessagingChannelHandler? = null
    private var socialHandler: SocialChannelHandler? = null

    override fun configureFlutterEngine(flutterEngine: FlutterEngine) {
        super.configureFlutterEngine(flutterEngine)
        val messenger = flutterEngine.dartExecutor.binaryMessenger
        val acct = AccountChannelHandler(messenger)
        val msg = MessagingChannelHandler(applicationContext, { this }, messenger)
        val soc = SocialChannelHandler(
            messenger = messenger,
            onSessionMutated = { acct.emitSessionChanged() },
            onConversationsMutated = { msg.emitSignal("conversations") }
        )
        acct.onAccountMutated = { soc.emitSignal("social") }
        accountHandler = acct
        messagingHandler = msg
        socialHandler = soc
    }
}
