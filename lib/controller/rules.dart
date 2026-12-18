part of '../controller.dart';

extension AppControllerRules on AppController {
  Future<void> handleQuickAddRule(Metadata metadata) async {
    final profile = _ref.read(currentProfileProvider);
    if (profile == null) {
      globalState.showNotifier(appLocalizations.nullProfileDesc);
      return;
    }
    final snippet = await _loadEffectiveSnippet(profile.id);
    if (snippet == null) return;
    final managed = profile.isManaged;
    final result = await globalState
        .showAdaptiveSheet<({List<Rule> rules, bool shared})>(
          child: AddRuleDialog(
            snippet: snippet,
            metadata: metadata,
            shared: managed ? true : null,
          ),
        );
    if (result == null) return;
    _prependRules(profile.id, result.rules, shared: result.shared);
    _showRuleAdded(profile.id, managed: managed);
  }

  Future<ClashConfigSnippet?> _loadEffectiveSnippet(String profileId) {
    return safeRun(
      () async => ClashConfigSnippet.fromJson(
        await globalState.getProfileSnippet(profileId, effective: true),
      ),
      needLoading: true,
    );
  }

  void _prependRules(
    String profileId,
    List<Rule> rules, {
    required bool shared,
  }) {
    if (shared) {
      _ref
          .read(managedSettingProvider.notifier)
          .updateState(
            (state) => state.copyWith(rules: [...rules, ...state.rules]),
          );
    } else {
      _ref.read(profilesProvider.notifier).updateProfile(profileId, (state) {
        final overrideData = state.overrideData;
        return state.copyWith(
          overrideData: overrideData.copyWith(
            enable: true,
            rule: overrideData.rule.updateRules(
              (current) => [...rules, ...current],
            ),
          ),
        );
      });
    }
    setupClashConfigDebounce();
  }

  void _showRuleAdded(String profileId, {required bool managed}) {
    globalState.showNotifier(
      managed ? appLocalizations.ruleAdded : appLocalizations.nonManagedRuleTip,
      actionLabel: appLocalizations.view,
      onAction: () {
        if (!this.context.mounted) return;
        BaseNavigator.push(
          this.context,
          OverrideProfileView(profileId: profileId),
        );
      },
    );
  }
}
