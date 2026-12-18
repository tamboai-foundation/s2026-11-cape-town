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

  VideoPost _parsePost(Map<String, dynamic> item) {
    final likes = {
      for (final id in item['likes'] as List? ?? const [])
        if (id is num) id.toInt(),
    };
    final rawAuthorAvatar = (item['authorAvatarPath'] as String?)?.trim();
    return VideoPost(
      id: (item['id'] as num).toInt(),
      authorId: (item['authorId'] as num).toInt(),
      authorName: item['authorName'] as String? ?? '',
      authorAvatarPath:
          (rawAuthorAvatar == null || rawAuthorAvatar.isEmpty) ? null : rawAuthorAvatar,
      caption: item['caption'] as String? ?? '',
      mediaPath: item['mediaPath'] as String? ?? '',
      time: DateTime.fromMillisecondsSinceEpoch(
        ((item['time'] as num?) ?? 0).toInt(),
      ),
      edited: item['edited'] as bool? ?? false,
      likes: likes,
      likeCount: (item['likeCount'] as num?)?.toInt() ?? likes.length,
      isLikedByCurrentUser: item['isLikedByCurrentUser'] as bool?,
      commentCount: (item['commentCount'] as num?)?.toInt(),
    );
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
        if (item is Map) _parsePost(Map<String, dynamic>.from(item)),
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

  Future<void> _invokeAndApplyOrRethrow(
      String method, [
        Map<String, Object?>? args,
      ]) async {
    try {
      final raw = await _channel.invokeMapMethod<String, dynamic>(method, args);
      if (raw != null) _applySnapshot(raw);
    } on PlatformException {
      await refresh();
      rethrow;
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

  Future<void> updateMyProfile({
    String? name,
    String? bio,
    String? avatarPath,
  }) async {
    final cleanAvatar = avatarPath?.trim();
    try {
      final raw = await _channel.invokeMapMethod<String, dynamic>(
        'updateMyProfile',
        {
          'name': name,
          'bio': bio,
          if (cleanAvatar != null) 'avatarPath': cleanAvatar,
        },
      );
      if (raw != null) _applySnapshot(raw);
    } on PlatformException {
      await refresh();
      rethrow;
    }
  }

  Future<void> deleteAccount() async {
    await _channel.invokeMethod<void>('deleteAccount');
    await refresh();
  }

  List<VideoPost> feed() =>
      [..._posts]..sort((a, b) => b.time.compareTo(a.time));

  List<VideoPost> userPosts(int userId) =>
      feed().where((p) => p.authorId == userId).toList();

  Future<List<VideoPost>> getFeed() async {
    try {
      final raw = await _channel.invokeListMethod<dynamic>('getFeed');
      if (raw == null) return feed();
      final parsed = [
        for (final item in raw)
          if (item is Map) _parsePost(Map<String, dynamic>.from(item)),
      ];
      _posts = parsed;
      notifyListeners();
      return feed();
    } on MissingPluginException {
      return feed();
    }
  }

  Future<List<VideoPost>> getPostsByUser(int userId) async {
    if (userId <= 0) return const [];
    try {
      final raw = await _channel.invokeListMethod<dynamic>(
        'getPostsByUser',
        {'userId': userId},
      );
      if (raw == null) return userPosts(userId);
      final parsed = [
        for (final item in raw)
          if (item is Map) _parsePost(Map<String, dynamic>.from(item)),
      ];
      final others = _posts.where((p) => p.authorId != userId);
      _posts = [...parsed, ...others];
      notifyListeners();
      return [...parsed]..sort((a, b) => b.time.compareTo(a.time));
    } on MissingPluginException {
      return userPosts(userId);
    }
  }

  Future<VideoPost> publish({required String caption, String? mediaPath}) async {
    final cleanCaption = caption.trim();
    final cleanPath = (mediaPath ?? '').trim();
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
      final postRaw = raw?['post'];
      if (postRaw is Map) {
        return _parsePost(Map<String, dynamic>.from(postRaw));
      }
      final postId = (raw?['postId'] as num?)?.toInt();
      if (postId != null) {
        for (final p in _posts) {
          if (p.id == postId) return p;
        }
      }
      return VideoPost(
        id: postId ?? _tempId--,
        authorId: me.id,
        caption: cleanCaption,
        mediaPath: cleanPath,
        time: DateTime.now(),
      );
    } on PlatformException {
      await refresh();
      rethrow;
    }
  }

  Future<void> editPost(int postId, String caption) async {
    final clean = caption.trim();
    await _invokeAndApplyOrRethrow('editPost', {
      'postId': postId,
      'caption': clean,
    });
  }

  Future<void> removePost(int postId) async {
    await _invokeAndApplyOrRethrow('deletePost', {'postId': postId});
  }

  Future<void> toggleLike(int postId) async {
    final meId = me.id;
    if (meId > 0) {
      _posts = [
        for (final p in _posts)
          if (p.id == postId)
            () {
              final nextLikes = p.likes.contains(meId)
                  ? ({...p.likes}..remove(meId))
                  : ({...p.likes, meId});
              return p.copyWith(
                likes: nextLikes,
                likeCount: nextLikes.length,
                isLikedByCurrentUser: nextLikes.contains(meId),
              );
            }()
          else
            p,
      ];
      notifyListeners();
    }
    await _invokeAndApplyOrRethrow('togglePostLike', {'postId': postId});
  }

  Future<void> addLike(int postId) =>
      _invokeAndApplyOrRethrow('addPostLike', {'postId': postId});

  Future<void> removeLike(int postId) =>
      _invokeAndApplyOrRethrow('removePostLike', {'postId': postId});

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
  Future<void> updateMyProfile({
    String? name,
    String? bio,
    String? avatarPath,
  }) =>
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
  Future<List<VideoPost>> getFeed() => _store.getFeed();

  @override
  Future<List<VideoPost>> getPostsByUser(int userId) =>
      _store.getPostsByUser(userId);

  @override
  Future<VideoPost> publish({required String caption, String? mediaPath}) =>
      _store.publish(caption: caption, mediaPath: mediaPath);

  @override
  Future<void> editPost(int postId, String caption) =>
      _store.editPost(postId, caption);

  @override
  Future<void> removePost(int postId) => _store.removePost(postId);

  @override
  Future<void> toggleLike(int postId) => _store.toggleLike(postId);

  @override
  Future<void> addLike(int postId) => _store.addLike(postId);

  @override
  Future<void> removeLike(int postId) => _store.removeLike(postId);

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