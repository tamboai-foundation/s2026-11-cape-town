import 'dart:async';

import 'package:flutter/foundation.dart';
import 'package:flutter/services.dart';

import 'social_bridge.dart';

/// Shared native store backed by TModeler (`com.ngoma/social`).
class SocialNativeStore extends ChangeNotifier {
  SocialNativeStore({required this.meName}) {
    _eventsSub = _events.receiveBroadcastStream().listen(
          (signal) {
        if (signal == 'social') {
          unawaited(refresh());
        }
      },
      onError: (Object _) {},
    );
    unawaited(refresh());
  }

  static const _channel = MethodChannel('com.ngoma/social');
  static const _events = EventChannel('com.ngoma/social/events');

  final String Function() meName;
  StreamSubscription<dynamic>? _eventsSub;

  int? _meId;
  List<SocialUser> _users = const [];
  List<VideoPost> _posts = const [];
  List<PostComment> _comments = const [];
  int _tempId = -1;

  Future<void> refresh() async {
    try {
      final raw = await _channel.invokeMapMethod<String, dynamic>('getSnapshot');
      if (raw != null) _applySnapshot(raw);
    } on MissingPluginException {
      // Tests or unsupported platform.
    } on PlatformException {
      // Keep current cache.
    }
  }

  void _applySnapshot(Map<String, dynamic> raw) {
    _meId = (raw['meId'] as num?)?.toInt();

    final rawUsers = raw['users'] as List? ?? const [];
    _users = [
      for (final item in rawUsers)
        if (item is Map) ...[
              () {
            final rawAvatar = (item['avatarPath'] as String?)?.trim();
            return SocialUser(
              id: (item['id'] as num).toInt(),
              username: item['username'] as String? ?? '',
              name: item['name'] as String? ?? 'Utilisateur',
              bio: item['bio'] as String? ?? '',
              city: item['city'] as String? ?? '',
              avatarPath:
              (rawAvatar == null || rawAvatar.isEmpty) ? null : rawAvatar,
              joinedAt: (item['joinedAt'] as num?) != null
                  ? DateTime.fromMillisecondsSinceEpoch(
                (item['joinedAt'] as num).toInt(),
              )
                  : null,
            );
          }(),
        ],
    ];

    final rawPosts = raw['posts'] as List? ?? const [];
    _posts = [
      for (final item in rawPosts)
        if (item is Map)
          VideoPost(
            id: (item['id'] as num).toInt(),
            authorId: (item['authorId'] as num).toInt(),
            caption: item['caption'] as String? ?? '',
            mediaPath: item['mediaPath'] as String? ?? '',
            time: DateTime.fromMillisecondsSinceEpoch(
              ((item['time'] as num?) ?? 0).toInt(),
            ),
            edited: item['edited'] as bool? ?? false,
            likes: {
              for (final id in item['likes'] as List? ?? const [])
                if (id is num) id.toInt(),
            },
          ),
    ];

    final rawComments = raw['comments'] as List? ?? const [];
    _comments = [
      for (final item in rawComments)
        if (item is Map)
          PostComment(
            id: (item['id'] as num).toInt(),
            postId: (item['postId'] as num).toInt(),
            authorId: (item['authorId'] as num).toInt(),
            text: item['text'] as String? ?? '',
            time: DateTime.fromMillisecondsSinceEpoch(
              ((item['time'] as num?) ?? 0).toInt(),
            ),
            parentId: (item['parentId'] as num?)?.toInt(),
            edited: item['edited'] as bool? ?? false,
            deleted: item['deleted'] as bool? ?? false,
            likes: {
              for (final id in item['likes'] as List? ?? const [])
                if (id is num) id.toInt(),
            },
          ),
    ];

    notifyListeners();
  }

  Future<void> _invokeAndApply(
      String method, [
        Map<String, Object?>? args,
      ]) async {
    try {
      final raw = await _channel.invokeMapMethod<String, dynamic>(method, args);
      if (raw != null) _applySnapshot(raw);
    } on PlatformException {
      await refresh();
    }
  }

  SocialUser get me {
    final id = _meId;
    if (id != null) {
      for (final u in _users) {
        if (u.id == id) return u;
      }
    }
    final fallbackName = meName().trim();
    return SocialUser(
      id: id ?? 0,
      name: fallbackName.isEmpty ? 'Moi' : fallbackName,
    );
  }

  List<SocialUser> users([String query = '']) {
    final q = query.trim().toLowerCase();
    if (q.isEmpty) return List<SocialUser>.from(_users);
    return _users
        .where(
          (u) =>
      u.name.toLowerCase().contains(q) ||
          u.bio.toLowerCase().contains(q) ||
          u.username.toLowerCase().contains(q) ||
          u.city.toLowerCase().contains(q),
    )
        .toList();
  }

  SocialUser? user(int id) {
    for (final u in _users) {
      if (u.id == id) return u;
    }
    return null;
  }

  void updateMyProfile({String? name, String? bio, String? avatarPath}) {
    final meId = _meId;
    final cleanAvatar = avatarPath?.trim();
    if (meId != null) {
      _users = [
        for (final u in _users)
          if (u.id == meId)
            u.copyWith(
              name: name?.trim().isNotEmpty == true ? name!.trim() : u.name,
              bio: bio?.trim() ?? u.bio,
              avatarPath: (cleanAvatar != null && cleanAvatar.isNotEmpty)
                  ? cleanAvatar
                  : u.avatarPath,
            )
          else
            u,
      ];
      notifyListeners();
    }
    unawaited(
      _invokeAndApply('updateMyProfile', {
        'name': name,
        'bio': bio,
        if (cleanAvatar != null) 'avatarPath': cleanAvatar,
      }),
    );
  }

  Future<void> deleteAccount() async {
    await _channel.invokeMethod<void>('deleteAccount');
    await refresh();
  }

  List<VideoPost> feed() =>
      [..._posts]..sort((a, b) => b.time.compareTo(a.time));

  List<VideoPost> userPosts(int userId) =>
      feed().where((p) => p.authorId == userId).toList();

  VideoPost publish({required String caption, String? mediaPath}) {
    final cleanCaption = caption.trim();
    final cleanPath = (mediaPath ?? '').trim();
    final optimistic = VideoPost(
      id: _tempId--,
      authorId: me.id,
      caption: cleanCaption,
      mediaPath: cleanPath,
      time: DateTime.now(),
    );
    _posts = [optimistic, ..._posts];
    notifyListeners();

    unawaited(() async {
      try {
        final raw = await _channel.invokeMapMethod<String, dynamic>(
          'publishPost',
          {'caption': cleanCaption, 'mediaPath': cleanPath},
        );
        final snap = raw?['snapshot'];
        if (snap is Map) {
          _applySnapshot(Map<String, dynamic>.from(snap));
        } else {
          await refresh();
        }
      } on PlatformException {
        await refresh();
      }
    }());
    return optimistic;
  }

  void editPost(int postId, String caption) {
    final meId = me.id;
    final clean = caption.trim();
    _posts = [
      for (final p in _posts)
        if (p.id == postId && p.authorId == meId)
          p.copyWith(caption: clean, edited: true)
        else
          p,
    ];
    notifyListeners();
    unawaited(_invokeAndApply('editPost', {'postId': postId, 'caption': clean}));
  }

  void removePost(int postId) {
    final meId = me.id;
    if (!_posts.any((p) => p.id == postId && p.authorId == meId)) return;
    _posts = _posts.where((p) => p.id != postId).toList();
    _comments = _comments.where((c) => c.postId != postId).toList();
    notifyListeners();
    unawaited(_invokeAndApply('deletePost', {'postId': postId}));
  }

  void toggleLike(int postId) {
    final meId = me.id;
    if (meId <= 0) return;
    _posts = [
      for (final p in _posts)
        if (p.id == postId)
          p.copyWith(
            likes: p.likes.contains(meId)
                ? ({...p.likes}..remove(meId))
                : ({...p.likes, meId}),
          )
        else
          p,
    ];
    notifyListeners();
    unawaited(_invokeAndApply('togglePostLike', {'postId': postId}));
  }

  List<PostComment> comments(int postId) =>
      _comments.where((c) => c.postId == postId).toList()
        ..sort((a, b) => a.time.compareTo(b.time));

  void addComment(int postId, String text, {int? parentId}) {
    final clean = text.trim();
    if (clean.isEmpty) return;
    final optimistic = PostComment(
      id: _tempId--,
      postId: postId,
      authorId: me.id,
      text: clean,
      time: DateTime.now(),
      parentId: parentId,
    );
    _comments = [..._comments, optimistic];
    notifyListeners();
    unawaited(
      _invokeAndApply('addComment', {
        'postId': postId,
        'text': clean,
        'parentId': parentId,
      }),
    );
  }

  void editComment(int commentId, String text) {
    final meId = me.id;
    final clean = text.trim();
    if (clean.isEmpty) return;
    _comments = [
      for (final c in _comments)
        if (c.id == commentId && c.authorId == meId)
          c.copyWith(text: clean, edited: true)
        else
          c,
    ];
    notifyListeners();
    unawaited(
      _invokeAndApply('editComment', {'commentId': commentId, 'text': clean}),
    );
  }

  void removeComment(int commentId) {
    final meId = me.id;
    _comments = [
      for (final c in _comments)
        if (c.id == commentId && c.authorId == meId)
          c.copyWith(text: '', deleted: true)
        else
          c,
    ];
    notifyListeners();
    unawaited(_invokeAndApply('deleteComment', {'commentId': commentId}));
  }

  void toggleCommentLike(int commentId) {
    final meId = me.id;
    if (meId <= 0) return;
    _comments = [
      for (final c in _comments)
        if (c.id == commentId)
          c.copyWith(
            likes: c.likes.contains(meId)
                ? ({...c.likes}..remove(meId))
                : ({...c.likes, meId}),
          )
        else
          c,
    ];
    notifyListeners();
    unawaited(
      _invokeAndApply('toggleCommentLike', {'commentId': commentId}),
    );
  }

  @override
  void dispose() {
    _eventsSub?.cancel();
    super.dispose();
  }
}

class UsersBridgeNative implements UsersBridge {
  UsersBridgeNative(this._store);
  final SocialNativeStore _store;

  @override
  void addListener(VoidCallback listener) => _store.addListener(listener);

  @override
  void removeListener(VoidCallback listener) => _store.removeListener(listener);

  @override
  SocialUser get me => _store.me;

  @override
  List<SocialUser> users([String query = '']) => _store.users(query);

  @override
  SocialUser? user(int id) => _store.user(id);

  @override
  void updateMyProfile({String? name, String? bio, String? avatarPath}) =>
      _store.updateMyProfile(name: name, bio: bio, avatarPath: avatarPath);

  @override
  Future<void> deleteAccount() => _store.deleteAccount();
}

class VideoBridgeNative implements VideoBridge {
  VideoBridgeNative(this._store);
  final SocialNativeStore _store;

  @override
  void addListener(VoidCallback listener) => _store.addListener(listener);

  @override
  void removeListener(VoidCallback listener) => _store.removeListener(listener);

  @override
  List<VideoPost> feed() => _store.feed();

  @override
  List<VideoPost> userPosts(int userId) => _store.userPosts(userId);

  @override
  VideoPost publish({required String caption, String? mediaPath}) =>
      _store.publish(caption: caption, mediaPath: mediaPath);

  @override
  void editPost(int postId, String caption) =>
      _store.editPost(postId, caption);

  @override
  void removePost(int postId) => _store.removePost(postId);

  @override
  void toggleLike(int postId) => _store.toggleLike(postId);

  @override
  List<PostComment> comments(int postId) => _store.comments(postId);

  @override
  void addComment(int postId, String text, {int? parentId}) =>
      _store.addComment(postId, text, parentId: parentId);

  @override
  void editComment(int commentId, String text) =>
      _store.editComment(commentId, text);

  @override
  void removeComment(int commentId) => _store.removeComment(commentId);

  @override
  void toggleCommentLike(int commentId) =>
      _store.toggleCommentLike(commentId);
}