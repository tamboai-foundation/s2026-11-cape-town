import 'package:flutter_riverpod/flutter_riverpod.dart';
import 'messaging_bridge.dart';
import 'messaging_bridge_native.dart';
import '../../providers/user_provider.dart';

/// Real UI <-> TModeler messaging bridge backed by Kotlin MethodChannel/EventChannel.
final messagingBridgeProvider = Provider<MessagingBridge>((ref) {
  ref.watch(userProvider.select((user) => (user.id, user.isAuthenticated)));
  return MessagingBridgeNative();
});
