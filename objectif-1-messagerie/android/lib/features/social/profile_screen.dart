import 'package:flutter/material.dart';
import 'package:flutter/services.dart';
import 'package:flutter_riverpod/flutter_riverpod.dart';
import 'package:go_router/go_router.dart';
import 'package:image_picker/image_picker.dart';
import 'package:ngoma/core/architecture/error_handling.dart';
import 'package:ngoma/core/platform/social/social_bridge.dart';
import 'package:ngoma/core/providers/user_provider.dart';
import 'package:ngoma_design/ngoma_design.dart';

import 'social_widgets.dart';

/// Mon profil (M1 SI, module 1) : modifier mon nom et ma description, voir mes vidéos, me déconnecter, supprimer mon compte.
class ProfileScreen extends ConsumerStatefulWidget {
  const ProfileScreen({super.key});

  @override
  ConsumerState<ProfileScreen> createState() => _ProfileScreenState();
}

class _ProfileScreenState extends ConsumerState<ProfileScreen> {
  late final TextEditingController _name;
  late final TextEditingController _bio;
  String? _pickedAvatarPath;
  bool _pickingPhoto = false;
  bool _saving = false;
  bool _deleting = false;
  bool _dirty = false;
  bool _saved = false;

  @override
  void initState() {
    super.initState();
    final me = ref.read(usersBridgeProvider).me;
    _name = TextEditingController(text: me.name);
    _bio = TextEditingController(text: me.bio);
  }

  void _syncControllersIfNeeded(SocialUser me) {
    if (_dirty) return;
    if (_name.text == me.name && _bio.text == me.bio) return;
    WidgetsBinding.instance.addPostFrameCallback((_) {
      if (!mounted || _dirty) return;
      if (_name.text != me.name) _name.text = me.name;
      if (_bio.text != me.bio) _bio.text = me.bio;
    });
  }

  @override
  void dispose() {
    _name.dispose();
    _bio.dispose();
    super.dispose();
  }

  Future<void> _pickAvatar() async {
    if (_pickingPhoto) return;
    setState(() => _pickingPhoto = true);
    try {
      final picker = ImagePicker();
      final XFile? file = await picker.pickImage(
        source: ImageSource.gallery,
        imageQuality: 80,
      );
      if (file != null && mounted) {
        setState(() {
          _pickedAvatarPath = file.path;
          _saved = false;
        });
      }
    } finally {
      if (mounted) {
        setState(() => _pickingPhoto = false);
      }
    }
  }

  Future<void> _saveProfile() async {
    if (_saving || _deleting) return;
    final cleanName = _name.text.trim();
    if (cleanName.isEmpty) {
      NgomaSnackbar.showWarning(context, 'Le nom ne peut pas être vide.');
      return;
    }
    setState(() {
      _saving = true;
      _saved = false;
    });
    try {
      await ref.read(usersBridgeProvider).updateMyProfile(
        name: cleanName,
        bio: _bio.text.trim(),
        avatarPath: _pickedAvatarPath,
      );
      if (!mounted) return;
      setState(() {
        _saved = true;
        _dirty = false;
        _pickedAvatarPath = null;
      });
      NgomaSnackbar.showSuccess(context, 'Profil enregistré.');
    } catch (error) {
      if (!mounted) return;
      final message = error is PlatformException
          ? (error.message ?? error.code)
          : 'Impossible d\'enregistrer le profil.';
      NgomaSnackbar.showError(context, message);
    } finally {
      if (mounted) {
        setState(() => _saving = false);
      }
    }
  }

  Future<void> _logout() async {
    await ref.read(userProvider.notifier).logout();
    if (mounted) context.go('/auth');
  }

  Future<void> _delete() async {
    if (_deleting || _saving) return;
    final ok = await showDialog<bool>(
      context: context,
      builder: (context) => AlertDialog(
        title: const Text('Supprimer le compte ?'),
        content: const Text('Cette action est définitive.'),
        actions: [
          TextButton(onPressed: () => Navigator.pop(context, false), child: const Text('Annuler')),
          TextButton(onPressed: () => Navigator.pop(context, true), child: const Text('Supprimer')),
        ],
      ),
    );
    if (ok != true || !mounted) return;
    setState(() => _deleting = true);
    try {
      await ref.read(usersBridgeProvider).deleteAccount();
      await _logout();
    } catch (error) {
      if (!mounted) return;
      final message = error is PlatformException
          ? (error.message ?? error.code)
          : 'Impossible de supprimer le compte.';
      NgomaSnackbar.showError(context, message);
    } finally {
      if (mounted) {
        setState(() => _deleting = false);
      }
    }
  }

  @override
  Widget build(BuildContext context) {
    final users = ref.watch(usersBridgeProvider);
    final videos = ref.watch(videoBridgeProvider);
    return Scaffold(
      appBar: AppBar(title: const Text('Profil')),
      body: ListenableBuilder(
        listenable: Listenable.merge([users, videos]),
        builder: (context, _) {
          final me = users.me;
          _syncControllersIfNeeded(me);
          final mine = videos.userPosts(me.id);
          return ListView(
            padding: const EdgeInsets.all(16),
            children: [
              Row(
                children: [
                  SocialAvatar(
                    name: me.name,
                    avatarPath: _pickedAvatarPath ?? me.avatarPath,
                    size: 72,
                  ),
                  const SizedBox(width: 14),
                  Expanded(
                    child: Column(
                      crossAxisAlignment: CrossAxisAlignment.start,
                      children: [
                        Text(
                          me.name,
                          style: const TextStyle(fontSize: 24, fontWeight: FontWeight.w800),
                        ),
                        Text(
                          '${mine.length} vidéo${mine.length > 1 ? 's' : ''} publiée${mine.length > 1 ? 's' : ''}',
                        ),
                        const SizedBox(height: 6),
                        TextButton.icon(
                          onPressed: _pickingPhoto ? null : _pickAvatar,
                          icon: const Icon(Icons.photo_library_outlined, size: 18),
                          label: Text(_pickingPhoto ? 'Ouverture...' : 'Changer la photo'),
                        ),
                      ],
                    ),
                  ),
                ],
              ),
              const SizedBox(height: 16),
              TextField(
                controller: _name,
                enabled: !_saving && !_deleting,
                onChanged: (_) => setState(() {
                  _dirty = true;
                  _saved = false;
                }),
                decoration: const InputDecoration(labelText: 'Nom'),
              ),
              const SizedBox(height: 12),
              TextField(
                controller: _bio,
                enabled: !_saving && !_deleting,
                onChanged: (_) => setState(() {
                  _dirty = true;
                  _saved = false;
                }),
                maxLines: 3,
                decoration: const InputDecoration(labelText: 'Description (bio)'),
              ),
              const SizedBox(height: 12),
              FilledButton(
                style: FilledButton.styleFrom(
                  backgroundColor: NgomaColors.brand,
                  minimumSize: const Size.fromHeight(48),
                ),
                onPressed: (_saving || _deleting) ? null : _saveProfile,
                child: Text(
                  _saving
                      ? 'Enregistrement...'
                      : _saved
                      ? 'Enregistré ✓'
                      : 'Enregistrer',
                ),
              ),
              const SizedBox(height: 24),
              const Text('Mes vidéos', style: TextStyle(fontWeight: FontWeight.w700)),
              const SizedBox(height: 10),
              if (mine.isEmpty)
                const Text("Vous n'avez rien publié pour l'instant.")
              else
                GridView.count(
                  crossAxisCount: 3,
                  shrinkWrap: true,
                  physics: const NeverScrollableScrollPhysics(),
                  mainAxisSpacing: 10,
                  crossAxisSpacing: 10,
                  childAspectRatio: 9 / 14,
                  children: [for (final p in mine) PostMiniature(post: p)],
                ),
              const SizedBox(height: 24),
              OutlinedButton(
                style: OutlinedButton.styleFrom(minimumSize: const Size.fromHeight(48)),
                onPressed: _deleting ? null : _logout,
                child: const Text('Se déconnecter'),
              ),
              const SizedBox(height: 10),
              OutlinedButton(
                style: OutlinedButton.styleFrom(
                  minimumSize: const Size.fromHeight(48),
                  foregroundColor: Colors.red.shade700,
                ),
                onPressed: _deleting ? null : _delete,
                child: Text(_deleting ? 'Suppression...' : 'Supprimer mon compte'),
              ),
            ],
          );
        },
      ),
    );
  }
}