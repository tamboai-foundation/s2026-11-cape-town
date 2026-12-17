/// Modèles d'interface du Module 1 SI (utilisateurs, publications vidéo, commentaires).
/// Ce sont les objets que les écrans affichent : à alimenter depuis VOS modèles TModeler.
library;

class SocialUser {
  final int id;
  final String username;
  final String name;
  final String bio;
  final String city;
  final String? avatarPath;
  final DateTime? joinedAt;

  const SocialUser({
    required this.id,
    this.username='',
    required this.name,
    this.bio = '',
    this.city='',
    this.avatarPath,
    this.joinedAt,
  });

  SocialUser copyWith({ String? username,String? name, String? bio, String? city,String? avatarPath,}) => SocialUser(
    id: id,
    username: username ?? this.username,
    name: name ?? this.name,
    bio: bio ?? this.bio,
    city: city ?? this.city,
    avatarPath: avatarPath ?? this.avatarPath,
    joinedAt: joinedAt,
  );
}

/// Publication : un média facultatif (photo ou vidéo) et une légende. `mediaPath` vide : légende seule, affichée sur une carte colorée.
class VideoPost {
  final int id;
  final int authorId;
  final String authorName;
  final String? authorAvatarPath;
  final String caption;
  final String mediaPath;
  final DateTime time;
  final bool edited;

  bool get hasMedia => mediaPath.isNotEmpty;
  bool get isImage => RegExp(r'\.(jpe?g|png|gif|webp|bmp|heic)$', caseSensitive: false).hasMatch(mediaPath);

  /// Identifiants des utilisateurs qui ont aimé la publication.
  final Set<int> likes;
  final int? _likeCount;
  final bool? _isLikedByCurrentUser;
  final int? commentCount;

  int get likeCount => _likeCount ?? likes.length;
  bool isLikedBy(int userId) => _isLikedByCurrentUser ?? likes.contains(userId);

  const VideoPost({
    required this.id,
    required this.authorId,
    this.authorName = '',
    this.authorAvatarPath,
    required this.caption,
    this.mediaPath = '',
    required this.time,
    this.edited = false,
    this.likes = const {},
    int? likeCount,
    bool? isLikedByCurrentUser,
    this.commentCount,
  })  : _likeCount = likeCount,
        _isLikedByCurrentUser = isLikedByCurrentUser;

  VideoPost copyWith({
    String? authorName,
    String? authorAvatarPath,
    String? caption,
    String? mediaPath,
    bool? edited,
    Set<int>? likes,
    int? likeCount,
    bool? isLikedByCurrentUser,
    int? commentCount,
  }) =>
      VideoPost(
        id: id,
        authorId: authorId,
        authorName: authorName ?? this.authorName,
        authorAvatarPath: authorAvatarPath ?? this.authorAvatarPath,
        caption: caption ?? this.caption,
        mediaPath: mediaPath ?? this.mediaPath,
        time: time,
        edited: edited ?? this.edited,
        likes: likes ?? this.likes,
        likeCount: likeCount ?? _likeCount,
        isLikedByCurrentUser: isLikedByCurrentUser ?? _isLikedByCurrentUser,
        commentCount: commentCount ?? this.commentCount,
      );
}

class PostComment {
  final int id;
  final int postId;
  final int authorId;
  final String text;
  final DateTime time;

  /// Réponse à un commentaire : identifiant du commentaire parent (un seul niveau dans l'interface).
  final int? parentId;
  final bool edited;
  final bool deleted;
  final Set<int> likes;

  const PostComment({
    required this.id,
    required this.postId,
    required this.authorId,
    required this.text,
    required this.time,
    this.parentId,
    this.edited = false,
    this.deleted = false,
    this.likes = const {},
  });

  PostComment copyWith({
    String? text,
    bool? edited,
    bool? deleted,
    Set<int>? likes,
  }) => PostComment(
    id: id,
    postId: postId,
    authorId: authorId,
    text: text ?? this.text,
    time: time,
    parentId: parentId,
    edited: edited ?? this.edited,
    deleted: deleted ?? this.deleted,
    likes: likes ?? this.likes,
  );
}
