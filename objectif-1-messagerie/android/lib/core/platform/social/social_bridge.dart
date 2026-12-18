import 'package:flutter/foundation.dart';
import 'package:flutter_riverpod/flutter_riverpod.dart';
import 'package:ngoma/core/providers/user_provider.dart';

import 'social_bridge_native.dart';
import 'social_models.dart';

export 'social_models.dart';

/// Interface UI <-> TModeler : gestion des utilisateurs (M1 SI, module 1).
/// Lectures synchrones + `Listenable` : l'écran se reconstruit quand les données changent.
abstract class UsersBridge implements Listenable {
  /// Utilisateur connecté.
  SocialUser get me;

  /// Tous les utilisateurs (moi en premier), filtrés par la recherche (nom ou description).
  List<SocialUser> users([String query = '']);
  SocialUser? user(int id);
  Future<void> updateMyProfile({String? name, String? bio, String? avatarPath});
  Future<void> deleteAccount();
}

/// Interface UI <-> TModeler : publications vidéo, likes, commentaires et réponses (M1 SI, module 3).
abstract class VideoBridge implements Listenable {
  /// Fil d'actualité : toutes les publications, la plus récente en premier.
  List<VideoPost> feed();
  List<VideoPost> userPosts(int userId);
  Future<List<VideoPost>> getFeed();
  Future<List<VideoPost>> getPostsByUser(int userId);
  Future<VideoPost> publish({required String caption, String? mediaPath});
  Future<void> editPost(int postId, String caption);
  Future<void> removePost(int postId);

  /// Aime ou n'aime plus (bascule) pour l'utilisateur connecté.
  Future<void> toggleLike(int postId);
  Future<void> addLike(int postId);
  Future<void> removeLike(int postId);
  List<PostComment> comments(int postId);
  void addComment(int postId, String text, {int? parentId});
  void editComment(int commentId, String text);
  void removeComment(int commentId);
  void toggleCommentLike(int commentId);
}

final socialNativeStoreProvider = Provider<SocialNativeStore>((ref) {
  ref.watch(userProvider.select((u) => (u.id, u.isAuthenticated)));
  final store = SocialNativeStore(
    meName: () => ref.read(userProvider).fullName,
  );
  ref.onDispose(store.dispose);
  return store;
});

final usersBridgeProvider = Provider<UsersBridge>(
  (ref) => UsersBridgeNative(ref.watch(socialNativeStoreProvider)),
);

final videoBridgeProvider = Provider<VideoBridge>(
  (ref) => VideoBridgeNative(ref.watch(socialNativeStoreProvider)),
);
