part of '../state.dart';

extension GlobalStateScripts on GlobalState {
  bool nodesScripted(Profile profile) =>
      profile.bundle == null && config.scriptProps.scriptOf(profile) != null;

  List<Map<String, dynamic>> _scriptNodes(Profile profile) =>
      nodesScripted(profile)
      ? config.nodes.scriptProxiesOf(profile.id)
      : const [];

  Future<String> _writeScriptedConfig(
    Profile profile, {
    bool silent = false,
  }) async {
    if (!_scriptActive(profile)) return '';
    final managed = profile.runsManagedScript;
    try {
      final script = managed
          ? await ManagedScript.script(
              config.managedProps,
              nodeNames: config.nodes.regionNodeNames,
            )
          : config.scriptProps.scriptOf(profile);
      if (script == null) return '';
      final refresh =
          !silent && managed && providerRefreshProfileId == profile.id;
      if (refresh) providerRefreshProfileId = null;
      return await writeScriptedConfig(
        profile,
        script,
        managed: managed,
        refresh: refresh,
        nodes: _scriptNodes(profile),
      );
    } catch (e) {
      commonPrint.error('Execution failed: $e', module: 'Script');
      if (!silent) {
        showNotifier('${appLocalizations.profileParseErrorDesc}: $e');
      }
      if (!managed) return '';
      if (ManagedScript.syncedVersion(config.managedProps) != null) {
        final bundled = await writeBundledManagedConfig(profile);
        if (bundled.isNotEmpty) return bundled;
      }
      final last = await _lastManagedConfig(profile);
      if (last.isEmpty) rethrow;
      return last;
    }
  }

  Future<String> _lastManagedConfig(Profile profile) async {
    final relayPath = await appPath.relayPath;
    final separator = Platform.pathSeparator;
    final cacheFile = File(
      '$relayPath${separator}cache-${profile.id}-managed.json',
    );
    if (!await cacheFile.exists()) return '';
    final file = File('$relayPath${separator}scripted-$_nextRelayStamp.json');
    await cacheFile.copy(file.path);
    return file.path;
  }

  Future<String> writeBundledManagedConfig(Profile profile) async {
    try {
      final fallback = await ManagedScript.script(
        config.managedProps,
        bundled: true,
        nodeNames: config.nodes.regionNodeNames,
      );
      return await writeScriptedConfig(profile, fallback, managed: true);
    } catch (e) {
      commonPrint.error('Bundled managed script failed: $e', module: 'Script');
      return '';
    }
  }

  Future<void> validateScript(Script script, {required bool managed}) async {
    Profile? profile = config.currentProfile;
    if (profile == null ||
        (profile.bundle != null && (managed || profile.isManaged)) ||
        !await profile.check()) {
      profile = null;
      for (final item in config.profiles) {
        if (item.bundle == null && await item.check()) {
          profile = item;
          break;
        }
      }
    }
    if (profile == null) {
      final stamp = _nextRelayStamp;
      final relayPath = await appPath.relayPath;
      final separator = Platform.pathSeparator;
      final input = File('$relayPath${separator}validate-in-$stamp.json');
      final output = File('$relayPath${separator}validate-out-$stamp.json');
      try {
        await input.parent.create(recursive: true);
        await input.writeAsString(
          '{"proxies":[],"proxy-groups":[],"rules":[]}',
          flush: true,
        );
        await JavaScriptRuntimeManager.evaluateScriptFile(
          scriptContent: await script.readContent(),
          inputPath: input.path,
          outputPath: output.path,
          profileName: '',
          customOptions: script.customOptions,
        );
      } finally {
        for (final file in [input, output]) {
          if (await file.exists()) {
            try {
              await file.delete();
            } catch (_) {}
          }
        }
      }
      return;
    }
    final scriptedPath = await writeScriptedConfig(
      profile,
      script,
      managed: managed,
      cache: false,
      nodes: managed ? const [] : _scriptNodes(profile),
    );
    try {
      final patchConfig = config.patchClashConfig;
      final realPatchConfig = patchConfig.copyWith.tun(
        enable: patchConfig.tun.enable && appState.realTunEnable,
      );
      final setupParams = SetupParams(
        selectedMap: profile.selectedMap,
        testUrl: config.appSetting.testUrl,
        profilePath: await appPath.getProfilePath(profile.id),
        ageSecretKey: profile.ageSecretKey ?? '',
        scriptedConfig: scriptedPath,
        patch: await buildPatchParams(
          patchConfig: realPatchConfig,
          profile: profile,
        ),
      );
      final message = await clashCore.validateConfig('', setup: setupParams);
      if (message.isNotEmpty) {
        throw message;
      }
    } finally {
      final file = File(scriptedPath);
      if (await file.exists()) {
        try {
          await file.delete();
        } catch (_) {}
      }
    }
  }

  Future<String> writeScriptedConfig(
    Profile profile,
    Script script, {
    bool managed = false,
    bool expandProviders = false,
    bool refresh = false,
    bool cache = true,
    List<Map<String, dynamic>> nodes = const [],
    String? name,
  }) async {
    final profileName = name != null && name.isNotEmpty
        ? name
        : profile.label ?? profile.id;
    final expand = managed || expandProviders;
    final stamp = _nextRelayStamp;
    final relayPath = await appPath.relayPath;
    final separator = Platform.pathSeparator;
    final file = File('$relayPath${separator}scripted-$stamp.json');
    final suffix = managed
        ? '-managed'
        : expand
        ? '-expanded'
        : '';
    final stem = '$relayPath${separator}cache-${profile.id}$suffix';
    return _scriptEvaluateLock.synchronized(() async {
      unawaited(_sweepRelay(relayPath));
      final cacheFile = File('$stem.json');
      final cacheKey = File('$stem.key');
      String? content;
      var digest = script.digest;
      var volatile = script.volatile;
      if (digest == null || volatile == null) {
        content = await script.readContent();
        digest = content.toMd5();
        volatile = volatileScriptPattern.hasMatch(content);
      }
      final key = !cache || volatile
          ? null
          : await _scriptedCacheKey(
              profile,
              script,
              digest,
              name: profileName,
              managed: expand,
              nodes: nodes,
            );
      final exported = File('$relayPath${separator}profile-$stamp.json');
      try {
        if (!refresh &&
            key != null &&
            await cacheFile.exists() &&
            await cacheKey.exists() &&
            await cacheKey.readAsString() == key) {
          await cacheFile.copy(file.path);
          return file.path;
        }
        await _exportProfileConfig(
          profile,
          exported.path,
          expand: expand,
          nodeDns: managed,
          refresh: refresh,
          nodes: nodes,
        );
        await JavaScriptRuntimeManager.evaluateScriptFile(
          scriptContent: content ?? await script.readContent(),
          inputPath: exported.path,
          outputPath: file.path,
          profileName: profileName,
          customOptions: script.customOptions,
        );
        if (key != null || (managed && cache)) {
          if (await cacheKey.exists()) {
            await cacheKey.delete();
          }
          await file.copy(cacheFile.path);
          if (key != null) {
            await cacheKey.writeAsString(key, flush: true);
          }
        }
        return file.path;
      } finally {
        if (await exported.exists()) {
          try {
            await exported.delete();
          } catch (_) {}
        }
      }
    });
  }

  Future<String> writeExpandedConfig(
    Profile profile, {
    bool refresh = false,
  }) async {
    final relayPath = await appPath.relayPath;
    final file = File(
      '$relayPath${Platform.pathSeparator}profile-$_nextRelayStamp.json',
    );
    await _scriptEvaluateLock.synchronized(
      () => _exportProfileConfig(
        profile,
        file.path,
        expand: true,
        nodeDns: false,
        refresh: refresh,
      ),
    );
    return file.path;
  }

  int get _nextRelayStamp {
    final now = DateTime.now().microsecondsSinceEpoch;
    _relayStamp = now > _relayStamp ? now : _relayStamp + 1;
    return _relayStamp;
  }

  Future<void> _sweepRelay(String relayPath) async {
    final expire = DateTime.now().subtract(const Duration(minutes: 10));
    try {
      await for (final entity in Directory(relayPath).list()) {
        if (entity is! File) continue;
        final name = entity.uri.pathSegments.last;
        if (name.startsWith('cache-')) continue;
        final stamp = _relayStampPattern.firstMatch(name)?.group(1);
        final created = stamp == null
            ? (await entity.stat()).modified
            : DateTime.fromMicrosecondsSinceEpoch(int.parse(stamp));
        if (created.isAfter(expire)) continue;
        await entity.delete();
      }
    } catch (_) {}
  }

  Future<String?> _scriptedCacheKey(
    Profile profile,
    Script script,
    String digest, {
    required String name,
    required bool managed,
    required List<Map<String, dynamic>> nodes,
  }) async {
    final profileFile = File(await appPath.getProfilePath(profile.id));
    if (!await profileFile.exists()) {
      return null;
    }
    if (managed) {
      final providers = Directory(
        '${await appPath.getProvidersDirPath(profile.id)}${Platform.pathSeparator}proxies',
      );
      if (await providers.exists() && !await providers.list().isEmpty) {
        return null;
      }
    }
    final stat = await profileFile.stat();
    return [
      scriptCacheVersion,
      stat.modified.microsecondsSinceEpoch,
      stat.size,
      profile.ageSecretKey ?? '',
      digest,
      name,
      json.encode(script.customOptions ?? const <String, bool>{}),
      json.encode(nodes),
    ].join('\n').toMd5();
  }

  Future<void> _exportProfileConfig(
    Profile profile,
    String output, {
    required bool expand,
    required bool nodeDns,
    required bool refresh,
    List<Map<String, dynamic>> nodes = const [],
  }) async {
    final providersPath = expand
        ? await appPath.getProvidersDirPath(profile.id)
        : null;
    final handler = clashLibHandler;
    if (handler != null) {
      return handler.exportConfig(
        profile.id,
        output,
        ageSecretKey: profile.ageSecretKey,
        providersPath: providersPath,
        refresh: refresh,
        nodeDns: nodeDns,
        nodes: nodes,
      );
    }
    return clashCore.exportConfig(
      profile.id,
      output,
      ageSecretKey: profile.ageSecretKey,
      expandProviders: expand,
      refresh: refresh,
      nodeDns: nodeDns,
      nodes: nodes,
    );
  }

  Future<Map<String, dynamic>?> _readScriptedSnippet(
    Profile profile, {
    bool silent = false,
  }) async {
    final String path;
    try {
      path = await _writeScriptedConfig(profile, silent: silent);
    } catch (_) {
      if (silent) rethrow;
      return null;
    }
    if (path.isEmpty) return null;
    final file = File(path);
    try {
      return await Isolate.run(() {
        final decoded = json.decode(file.readAsStringSync()) as Map;
        return <String, dynamic>{
          for (final key in _profileSnippetKeys)
            if (decoded.containsKey(key)) key: decoded[key],
        };
      });
    } finally {
      if (await file.exists()) {
        await file.delete();
      }
    }
  }

  Future<int> getProfileProxyCount(String profileId) async {
    final stat = await File(await appPath.getProfilePath(profileId)).stat();
    final modified = stat.modified.microsecondsSinceEpoch;
    final providers = Directory(
      '${await appPath.getProvidersDirPath(profileId)}${Platform.pathSeparator}proxies',
    );
    var providersModified = 0;
    var providersSize = 0;
    if (await providers.exists()) {
      await for (final entity in providers.list()) {
        if (entity is! File) continue;
        final providerStat = await entity.stat();
        providersSize += providerStat.size;
        final providerModified = providerStat.modified.microsecondsSinceEpoch;
        if (providerModified > providersModified) {
          providersModified = providerModified;
        }
      }
    }
    final cache = File(
      '${await appPath.relayPath}${Platform.pathSeparator}cache-$profileId-count.json',
    );
    try {
      if (json.decode(await cache.readAsString())
          case {
            'modified': final int cachedModified,
            'size': final int cachedSize,
            'providers-modified': final int cachedProvidersModified,
            'providers-size': final int cachedProvidersSize,
            'count': final int count,
          }
          when cachedModified == modified &&
              cachedSize == stat.size &&
              cachedProvidersModified == providersModified &&
              cachedProvidersSize == providersSize) {
        return count;
      }
    } catch (_) {}
    final count = await clashCore.getProxyCount(
      profileId,
      ageSecretKey: config.profiles.getProfile(profileId)?.ageSecretKey,
    );
    try {
      await cache.writeAsString(
        json.encode({
          'modified': modified,
          'size': stat.size,
          'providers-modified': providersModified,
          'providers-size': providersSize,
          'count': count,
        }),
        flush: true,
      );
    } catch (_) {}
    return count;
  }

  Future<Map<String, dynamic>> getProfileSnippet(
    String profileId, {
    bool effective = false,
    bool silent = false,
  }) async {
    final profile = config.profiles.getProfile(profileId);
    if (effective && profile != null) {
      final scripted = await _readScriptedSnippet(profile, silent: silent);
      if (scripted != null) return scripted;
    }
    final ageSecretKey = profile?.ageSecretKey;
    final disabledGroups =
        effective && profile != null && !_groupSwitchesIgnored(profile)
        ? [
            for (final entry in profile.groupSwitches.entries)
              if (!entry.value) entry.key,
          ]
        : const <String>[];
    return await switch (clashLibHandler != null) {
      true => clashLibHandler!.getConfig(
        profileId,
        ageSecretKey: ageSecretKey,
        disabledGroups: disabledGroups,
        snippet: true,
      ),
      false => clashCore.getConfig(
        profileId,
        ageSecretKey: ageSecretKey,
        disabledGroups: disabledGroups,
        snippet: true,
      ),
    };
  }
}
