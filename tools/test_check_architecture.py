#!/usr/bin/env python3
"""Self-tests for tools/check_architecture.py (I.3a.27).

Covers positive and negative examples for all 9 architectural rules,
alias/FQN/same-package resolution, homonymous symbols, comments/strings,
narrow exception boundaries, cycle detection, and non-zero exit codes.
"""

from __future__ import annotations

import copy
import io
import json
from pathlib import Path
import sys
import tempfile
import unittest
from contextlib import redirect_stderr, redirect_stdout
from typing import Dict, List

TOOLS_DIR = Path(__file__).resolve().parent
REPO_ROOT = TOOLS_DIR.parent
sys.path.insert(0, str(TOOLS_DIR))

import check_architecture as arch  # noqa: E402


def _write_files(root: Path, files: Dict[str, str]) -> None:
    for rel, content in files.items():
        target = root / rel
        target.parent.mkdir(parents=True, exist_ok=True)
        target.write_text(content, encoding="utf-8")


def _minimal_clean_project() -> Dict[str, str]:
    """Return a minimal valid Kotlin project matching the I.3a.26 architectural contract."""
    return {
        "ru/schedulekemsu/app/KemsuApplication.kt": """
            package ru.schedulekemsu.app
            import android.app.Application
            import ru.schedulekemsu.app.di.AppContainer
            class KemsuApplication : Application() {
              internal val appContainer: AppContainer by lazy { AppContainer.create(this) }
            }
        """,
        "ru/schedulekemsu/app/MainActivity.kt": """
            package ru.schedulekemsu.app
            import android.os.Bundle
            import androidx.activity.ComponentActivity
            import androidx.lifecycle.ViewModelProvider
            import ru.schedulekemsu.app.presentation.auth.AuthViewModel
            import ru.schedulekemsu.app.presentation.profile.ProfileViewModel
            import ru.schedulekemsu.app.presentation.profile.SubgroupViewModel
            import ru.schedulekemsu.app.ui.auth.LoginScreen
            class MainActivity : ComponentActivity() {
              private val appContainer by lazy { (application as KemsuApplication).appContainer }
              private val authModel by lazy {
                ViewModelProvider(this, appContainer.authViewModelFactory)[AuthViewModel::class.java]
              }
              private val profileModel by lazy {
                ViewModelProvider(this, appContainer.profileViewModelFactory)[ProfileViewModel::class.java]
              }
              private val subgroupModel by lazy {
                ViewModelProvider(this, appContainer.subgroupViewModelFactory)[SubgroupViewModel::class.java]
              }
              fun render() {
                LoginScreen(onSubmit = authModel::submit)
                ScheduleAppNavigation(profileModel, { subgroupModel })
              }
            }
        """,
        "ru/schedulekemsu/app/ScheduleNavigation.kt": """
            package ru.schedulekemsu.app
            import androidx.compose.runtime.Composable
            import androidx.lifecycle.ViewModelProvider
            import androidx.navigation.NavBackStackEntry
            import androidx.navigation.NavHostController
            import ru.schedulekemsu.app.domain.model.AccountIdentity
            import ru.schedulekemsu.app.presentation.profile.ProfileViewModel
            import ru.schedulekemsu.app.presentation.profile.SubgroupViewModel
            import ru.schedulekemsu.app.presentation.schedule.external.ExternalScheduleViewModel
            import ru.schedulekemsu.app.ui.schedule.ScheduleDestinationScreen
            internal sealed interface ScheduleRoute
            @Composable
            internal fun ScheduleAppNavigation(
              profileModel: ProfileViewModel,
              subgroups: () -> SubgroupViewModel,
              entry: NavBackStackEntry? = null,
              navController: NavHostController? = null,
              account: AccountIdentity? = null,
              externalFactory: (() -> ViewModelProvider.Factory)? = null,
            ) {
              val ext = if (entry != null && externalFactory != null) {
                ViewModelProvider(entry, externalFactory())[ExternalScheduleViewModel::class.java]
              } else null
              ScheduleDestinationScreen(title = ext?.title ?: profileModel.title)
            }
        """,
        "ru/schedulekemsu/app/ScheduleModels.kt": """
            package ru.schedulekemsu.app
            data class Choice(val id: Int, val name: String)
            class NetworkCoordinator
            class EiosApi(private val coordinator: NetworkCoordinator = NetworkCoordinator()) {
              companion object { const val WEB_PROFILE = "/profile" }
            }
            class LocalData {
              fun open() = ru.schedulekemsu.app.room.UniversityRoomDatabase.openApplication()
            }
            class UserProfile {
              fun decode(): android.graphics.Bitmap? = android.graphics.BitmapFactory.decodeByteArray(ByteArray(0), 0, 0)
            }
        """,
        "ru/schedulekemsu/app/room/UniversityRoomDatabase.kt": """
            package ru.schedulekemsu.app.room
            import androidx.room.Dao
            import androidx.room.Database
            import ru.schedulekemsu.app.Choice
            @Dao
            interface ScheduleDao { fun load(): Choice }
            @Database
            abstract class UniversityRoomDatabase {
              companion object { fun openApplication(): UniversityRoomDatabase = error("stub") }
            }
        """,
        "ru/schedulekemsu/app/domain/model/AccountIdentity.kt": """
            package ru.schedulekemsu.app.domain.model
            import ru.schedulekemsu.app.Choice
            data class AccountIdentity(val login: String, val choice: Choice? = null)
        """,
        "ru/schedulekemsu/app/data/auth/AuthRepository.kt": """
            package ru.schedulekemsu.app.data.auth
            import ru.schedulekemsu.app.domain.model.AccountIdentity
            class AuthRepository { fun current(): AccountIdentity? = null }
        """,
        "ru/schedulekemsu/app/data/session/LocalSessionRestorer.kt": """
            package ru.schedulekemsu.app.data.session
            import ru.schedulekemsu.app.data.auth.AuthRepository
            class LocalSessionRestorer(private val auth: AuthRepository)
        """,
        "ru/schedulekemsu/app/data/profile/PhotoCodec.kt": """
            package ru.schedulekemsu.app.data.profile
            interface PhotoCodec { fun decode(raw: String): ByteArray }
            class ProfileRepository(private val codec: PhotoCodec)
        """,
        "ru/schedulekemsu/app/data/local/AndroidPhotoCodec.kt": """
            package ru.schedulekemsu.app.data.local
            import android.util.Base64
            import ru.schedulekemsu.app.data.profile.PhotoCodec
            object AndroidPhotoCodec : PhotoCodec {
              override fun decode(raw: String): ByteArray = Base64.decode(raw, 0)
            }
        """,
        "ru/schedulekemsu/app/data/schedule/cache/ScheduleCacheStore.kt": """
            package ru.schedulekemsu.app.data.schedule.cache
            class ScheduleCacheStore
        """,
        "ru/schedulekemsu/app/presentation/auth/AuthViewModel.kt": """
            package ru.schedulekemsu.app.presentation.auth
            import androidx.lifecycle.ViewModel
            import ru.schedulekemsu.app.data.auth.AuthRepository
            class AuthViewModel(private val auth: AuthRepository) : ViewModel() {
              fun submit() = Unit
            }
        """,
        "ru/schedulekemsu/app/presentation/profile/ProfileViewModel.kt": """
            package ru.schedulekemsu.app.presentation.profile
            import androidx.lifecycle.ViewModel
            import ru.schedulekemsu.app.data.profile.ProfileRepository
            class ProfileViewModel(private val repo: ProfileRepository) : ViewModel() {
              val title: String = "Profile"
            }
        """,
        "ru/schedulekemsu/app/presentation/profile/SubgroupViewModel.kt": """
            package ru.schedulekemsu.app.presentation.profile
            import androidx.lifecycle.ViewModel
            class SubgroupViewModel : ViewModel()
        """,
        "ru/schedulekemsu/app/presentation/schedule/ScheduleStateModels.kt": """
            package ru.schedulekemsu.app.presentation.schedule
            data class ScheduleDisplay(val label: String)
            fun withScheduleRefreshFinished(display: ScheduleDisplay, key: String, token: Long): ScheduleDisplay = display
        """,
        "ru/schedulekemsu/app/presentation/schedule/ScheduleDayActions.kt": """
            package ru.schedulekemsu.app.presentation.schedule
            import ru.schedulekemsu.app.presentation.schedule.loading.ScheduleLoadState
            class ScheduleDayActions(val state: ScheduleLoadState)
        """,
        "ru/schedulekemsu/app/presentation/schedule/loading/ScheduleLoadState.kt": """
            package ru.schedulekemsu.app.presentation.schedule.loading
            import ru.schedulekemsu.app.presentation.schedule.ScheduleDisplay
            class ScheduleLoadState(val display: ScheduleDisplay)
            class ExtraLoadingHelper
        """,
        "ru/schedulekemsu/app/presentation/schedule/external/ExternalScheduleViewModel.kt": """
            package ru.schedulekemsu.app.presentation.schedule.external
            import androidx.lifecycle.ViewModel
            class ExternalScheduleViewModel : ViewModel() {
              val title: String = "External"
            }
        """,
        "ru/schedulekemsu/app/ui/auth/AuthScreen.kt": """
            package ru.schedulekemsu.app.ui.auth
            import androidx.compose.runtime.Composable
            @Composable
            fun LoginScreen(onSubmit: () -> Unit) { onSubmit() }
        """,
        "ru/schedulekemsu/app/ui/schedule/ScheduleScreen.kt": """
            package ru.schedulekemsu.app.ui.schedule
            import androidx.compose.runtime.Composable
            @Composable
            fun ScheduleDestinationScreen(title: String) { title.length }
        """,
        "ru/schedulekemsu/app/di/AppContainer.kt": """
            package ru.schedulekemsu.app.di
            import android.content.Context
            import androidx.lifecycle.ViewModel
            import androidx.lifecycle.ViewModelProvider
            import kotlinx.coroutines.CoroutineScope
            import ru.schedulekemsu.app.EiosApi
            import ru.schedulekemsu.app.LocalData
            import ru.schedulekemsu.app.NetworkCoordinator
            import ru.schedulekemsu.app.data.auth.AuthRepository
            import ru.schedulekemsu.app.data.local.AndroidPhotoCodec
            import ru.schedulekemsu.app.data.profile.ProfileRepository
            import ru.schedulekemsu.app.data.schedule.cache.ScheduleCacheStore
            import ru.schedulekemsu.app.data.session.LocalSessionRestorer
            import ru.schedulekemsu.app.presentation.auth.AuthViewModel
            import ru.schedulekemsu.app.presentation.profile.ProfileViewModel
            import ru.schedulekemsu.app.presentation.profile.SubgroupViewModel
            import ru.schedulekemsu.app.presentation.schedule.external.ExternalScheduleViewModel
            class AppContainer(private val containerScope: CoroutineScope? = null) {
              val network = NetworkCoordinator()
              val api = EiosApi(coordinator = network)
              val localData = LocalData()
              val authRepository = AuthRepository()
              val profileRepository = ProfileRepository(AndroidPhotoCodec)
              val cacheStore = ScheduleCacheStore()
              val restorer = LocalSessionRestorer(authRepository)
              val authViewModelFactory = object : ViewModelProvider.Factory {
                override fun <T : ViewModel> create(modelClass: Class<T>): T = AuthViewModel(authRepository) as T
              }
              val profileViewModelFactory = object : ViewModelProvider.Factory {
                override fun <T : ViewModel> create(modelClass: Class<T>): T = ProfileViewModel(profileRepository) as T
              }
              val subgroupViewModelFactory = object : ViewModelProvider.Factory {
                override fun <T : ViewModel> create(modelClass: Class<T>): T = SubgroupViewModel() as T
              }
              fun externalFactory() = object : ViewModelProvider.Factory {
                override fun <T : ViewModel> create(modelClass: Class<T>): T = ExternalScheduleViewModel() as T
              }
              companion object {
                fun create(context: Context): AppContainer = AppContainer()
              }
            }
        """,
    }


def _minimal_config() -> Dict[str, object]:
    """Minimal config aligned with _minimal_clean_project()."""
    return {
        "schema_version": 1,
        "base_package": "ru.schedulekemsu.app",
        "entry_and_binding_files": {
            "application": "ru/schedulekemsu/app/KemsuApplication.kt",
            "activity": "ru/schedulekemsu/app/MainActivity.kt",
            "navigation": "ru/schedulekemsu/app/ScheduleNavigation.kt",
            "di": ["ru/schedulekemsu/app/di/AppContainer.kt"],
        },
        "single_owner_creation_points": {
            "ru.schedulekemsu.app.di.AppContainer": [
                "ru/schedulekemsu/app/KemsuApplication.kt",
                "ru/schedulekemsu/app/di/AppContainer.kt",
            ],
            "ru.schedulekemsu.app.data.auth.AuthRepository": [
                "ru/schedulekemsu/app/di/AppContainer.kt"
            ],
            "ru.schedulekemsu.app.data.profile.ProfileRepository": [
                "ru/schedulekemsu/app/di/AppContainer.kt"
            ],
            "ru.schedulekemsu.app.data.schedule.cache.ScheduleCacheStore": [
                "ru/schedulekemsu/app/di/AppContainer.kt"
            ],
            "ru.schedulekemsu.app.data.session.LocalSessionRestorer": [
                "ru/schedulekemsu/app/di/AppContainer.kt"
            ],
            "ru.schedulekemsu.app.NetworkCoordinator": [
                "ru/schedulekemsu/app/di/AppContainer.kt"
            ],
            "ru.schedulekemsu.app.EiosApi": ["ru/schedulekemsu/app/di/AppContainer.kt"],
            "ru.schedulekemsu.app.LocalData": ["ru/schedulekemsu/app/di/AppContainer.kt"],
            "ru.schedulekemsu.app.room.UniversityRoomDatabase": [
                "ru/schedulekemsu/app/ScheduleModels.kt",
                "ru/schedulekemsu/app/room/UniversityRoomDatabase.kt",
            ],
        },
        "removed_legacy_symbols": {
            "fqns": [
                "ru.schedulekemsu.app.ScheduleRepository",
                "ru.schedulekemsu.app.data.schedule.ScheduleRepository",
                "ru.schedulekemsu.app.ScheduleViewModel",
                "ru.schedulekemsu.app.presentation.schedule.ScheduleViewModel",
                "ru.schedulekemsu.app.ui.design.AppThemeMode",
            ],
            "member_names": ["legacyRepository", "scheduleViewModelFactory"],
            "forbidden_two_arg_calls": [
                "ru.schedulekemsu.app.presentation.schedule.withScheduleRefreshFinished"
            ],
        },
        "kmp_platform_adapters": {
            "data_adapters": [
                {
                    "file": "ru/schedulekemsu/app/data/local/AndroidPhotoCodec.kt",
                    "allowed_prefixes": ["android.util.Base64"],
                    "category": "intended_contract",
                    "reason": "Android PhotoCodec adapter.",
                }
            ],
            "root_platform_files": [
                "ru/schedulekemsu/app/KemsuApplication.kt",
                "ru/schedulekemsu/app/MainActivity.kt",
                "ru/schedulekemsu/app/ScheduleNavigation.kt",
            ],
        },
        "exceptions": [
            {
                "id": "EXC-CREATE-01",
                "rule": "SINGLE_PRODUCTION_CREATION_POINTS",
                "category": "intended_contract",
                "file": "ru/schedulekemsu/app/ScheduleModels.kt",
                "target": "ru.schedulekemsu.app.NetworkCoordinator",
                "reason": "Default constructor parameter in EiosApi for tests.",
            },
            {
                "id": "EXC-PKG-ROOT-01",
                "rule": "PACKAGE_DIRECTION_AND_CYCLES",
                "category": "intended_contract",
                "file": "ru/schedulekemsu/app/KemsuApplication.kt",
                "from_package": "ru.schedulekemsu.app",
                "to_package": "ru.schedulekemsu.app.di",
                "symbols": ["ru.schedulekemsu.app.di.AppContainer"],
                "reason": "Application entry point creates AppContainer.",
            },
            {
                "id": "EXC-PKG-ROOT-02",
                "rule": "PACKAGE_DIRECTION_AND_CYCLES",
                "category": "intended_contract",
                "file": "ru/schedulekemsu/app/MainActivity.kt",
                "from_package": "ru.schedulekemsu.app",
                "to_package": "ru.schedulekemsu.app.presentation.auth",
                "symbols": ["ru.schedulekemsu.app.presentation.auth.AuthViewModel"],
                "reason": "Activity entry point binds AuthViewModel.",
            },
            {
                "id": "EXC-PKG-ROOT-03",
                "rule": "PACKAGE_DIRECTION_AND_CYCLES",
                "category": "intended_contract",
                "file": "ru/schedulekemsu/app/MainActivity.kt",
                "from_package": "ru.schedulekemsu.app",
                "to_package": "ru.schedulekemsu.app.presentation.profile",
                "symbols": [
                    "ru.schedulekemsu.app.presentation.profile.ProfileViewModel",
                    "ru.schedulekemsu.app.presentation.profile.SubgroupViewModel",
                ],
                "reason": "Activity entry point binds ProfileViewModel and SubgroupViewModel.",
            },
            {
                "id": "EXC-PKG-ROOT-04",
                "rule": "PACKAGE_DIRECTION_AND_CYCLES",
                "category": "intended_contract",
                "file": "ru/schedulekemsu/app/MainActivity.kt",
                "from_package": "ru.schedulekemsu.app",
                "to_package": "ru.schedulekemsu.app.ui.auth",
                "symbols": ["ru.schedulekemsu.app.ui.auth.LoginScreen"],
                "reason": "Activity entry point renders LoginScreen.",
            },
            {
                "id": "EXC-PKG-ROOT-05",
                "rule": "PACKAGE_DIRECTION_AND_CYCLES",
                "category": "intended_contract",
                "file": "ru/schedulekemsu/app/ScheduleNavigation.kt",
                "from_package": "ru.schedulekemsu.app",
                "to_package": "ru.schedulekemsu.app.domain.model",
                "symbols": ["ru.schedulekemsu.app.domain.model.AccountIdentity"],
                "reason": "Navigation binding scopes destinations by AccountIdentity.",
            },
            {
                "id": "EXC-PKG-ROOT-06",
                "rule": "PACKAGE_DIRECTION_AND_CYCLES",
                "category": "intended_contract",
                "file": "ru/schedulekemsu/app/ScheduleNavigation.kt",
                "from_package": "ru.schedulekemsu.app",
                "to_package": "ru.schedulekemsu.app.presentation.profile",
                "symbols": [
                    "ru.schedulekemsu.app.presentation.profile.ProfileViewModel",
                    "ru.schedulekemsu.app.presentation.profile.SubgroupViewModel",
                ],
                "reason": "Navigation binding wires Profile/Subgroup ViewModels.",
            },
            {
                "id": "EXC-PKG-ROOT-07",
                "rule": "PACKAGE_DIRECTION_AND_CYCLES",
                "category": "intended_contract",
                "file": "ru/schedulekemsu/app/ScheduleNavigation.kt",
                "from_package": "ru.schedulekemsu.app",
                "to_package": "ru.schedulekemsu.app.presentation.schedule.external",
                "symbols": [
                    "ru.schedulekemsu.app.presentation.schedule.external.ExternalScheduleViewModel"
                ],
                "reason": "Navigation binding creates ExternalScheduleViewModel.",
            },
            {
                "id": "EXC-PKG-ROOT-08",
                "rule": "PACKAGE_DIRECTION_AND_CYCLES",
                "category": "intended_contract",
                "file": "ru/schedulekemsu/app/ScheduleNavigation.kt",
                "from_package": "ru.schedulekemsu.app",
                "to_package": "ru.schedulekemsu.app.ui.schedule",
                "symbols": ["ru.schedulekemsu.app.ui.schedule.ScheduleDestinationScreen"],
                "reason": "Navigation binding renders ScheduleDestinationScreen.",
            },
            {
                "id": "EXC-ARCH08-ROOT-ROOM",
                "rule": "PACKAGE_DIRECTION_AND_CYCLES",
                "category": "temporary_exception",
                "issue": "ARCH-08",
                "roadmap_task": "I.6.5",
                "file": "ru/schedulekemsu/app/ScheduleModels.kt",
                "from_package": "ru.schedulekemsu.app",
                "to_package": "ru.schedulekemsu.app.room",
                "symbols": ["ru.schedulekemsu.app.room.UniversityRoomDatabase"],
                "reason": "Simulated ARCH-08 root LocalData -> room link.",
            },
            {
                "id": "EXC-ARCH08-SCHED",
                "rule": "PACKAGE_DIRECTION_AND_CYCLES",
                "category": "temporary_exception",
                "issue": "ARCH-08",
                "roadmap_task": "I.6.5",
                "file": "ru/schedulekemsu/app/presentation/schedule/ScheduleDayActions.kt",
                "from_package": "ru.schedulekemsu.app.presentation.schedule",
                "to_package": "ru.schedulekemsu.app.presentation.schedule.loading",
                "symbols": [
                    "ru.schedulekemsu.app.presentation.schedule.loading.ScheduleLoadState"
                ],
                "reason": "Simulated ARCH-08 narrow intra-feature cycle.",
            },
            {
                "id": "EXC-ARCH11-BMP",
                "rule": "KMP_PORTABLE_NO_PLATFORM",
                "category": "temporary_exception",
                "issue": "ARCH-11",
                "roadmap_task": "II.1.4",
                "file": "ru/schedulekemsu/app/ScheduleModels.kt",
                "target": "android.graphics.Bitmap",
                "reason": "Simulated ARCH-11 Bitmap helper.",
            },
            {
                "id": "EXC-ARCH11-BMPF",
                "rule": "KMP_PORTABLE_NO_PLATFORM",
                "category": "temporary_exception",
                "issue": "ARCH-11",
                "roadmap_task": "II.1.4",
                "file": "ru/schedulekemsu/app/ScheduleModels.kt",
                "target": "android.graphics.BitmapFactory",
                "reason": "Simulated ARCH-11 BitmapFactory helper.",
            },
        ],
    }


class ArchitectureCheckTest(unittest.TestCase):
    def _run_synthetic(
        self,
        overrides: Dict[str, str] | None = None,
        config_override: Dict[str, object] | None = None,
        extra_legacy_files: Dict[str, str] | None = None,
    ) -> arch.AnalysisResult:
        files = _minimal_clean_project()
        if overrides:
            files.update(overrides)
        cfg = copy.deepcopy(config_override if config_override is not None else _minimal_config())
        with tempfile.TemporaryDirectory() as tmp:
            tmp_path = Path(tmp)
            main_root = tmp_path / "main"
            _write_files(main_root, files)
            extra_roots: List[Path] = []
            if extra_legacy_files:
                extra_root = tmp_path / "test"
                _write_files(extra_root, extra_legacy_files)
                extra_roots.append(extra_root)
            return arch.analyze_source_tree(main_root, cfg, extra_legacy_roots=extra_roots)

    def _rules(self, result: arch.AnalysisResult) -> List[str]:
        return [v.rule for v in result.violations]

    # --- Baseline & extensibility (Section 1 & 6) ---

    def test_clean_architecture_passes_and_allows_future_viewmodel_and_repository(self) -> None:
        result = self._run_synthetic(
            overrides={
                "ru/schedulekemsu/app/data/assignments/AssignmentRepository.kt": """
                    package ru.schedulekemsu.app.data.assignments
                    class AssignmentRepository
                """,
                "ru/schedulekemsu/app/presentation/assignments/AssignmentsViewModel.kt": """
                    package ru.schedulekemsu.app.presentation.assignments
                    import androidx.lifecycle.ViewModel
                    import ru.schedulekemsu.app.data.assignments.AssignmentRepository
                    class AssignmentsViewModel(private val repo: AssignmentRepository) : ViewModel()
                """,
            }
        )
        self.assertEqual(result.violations, [])
        self.assertIn(
            "ru.schedulekemsu.app.presentation.assignments.AssignmentsViewModel",
            result.viewmodels_discovered,
        )

    # --- Rule 1: VM -> VM ---

    def test_rule1_detects_vm_to_vm_via_import_alias_fqn_and_same_package(self) -> None:
        # 1a. Alias import
        res_alias = self._run_synthetic(
            overrides={
                "ru/schedulekemsu/app/presentation/auth/AuthViewModel.kt": """
                    package ru.schedulekemsu.app.presentation.auth
                    import androidx.lifecycle.ViewModel
                    import ru.schedulekemsu.app.presentation.profile.ProfileViewModel as OtherVm
                    class AuthViewModel(private val other: OtherVm) : ViewModel() { fun submit() = Unit }
                """
            }
        )
        self.assertIn("VM_NO_VM_DEPENDENCY", self._rules(res_alias))

        # 1b. Fully-qualified name without import
        res_fqn = self._run_synthetic(
            overrides={
                "ru/schedulekemsu/app/presentation/auth/AuthViewModel.kt": """
                    package ru.schedulekemsu.app.presentation.auth
                    import androidx.lifecycle.ViewModel
                    class AuthViewModel(
                      private val other: ru.schedulekemsu.app.presentation.profile.ProfileViewModel,
                    ) : ViewModel() { fun submit() = Unit }
                """
            }
        )
        self.assertIn("VM_NO_VM_DEPENDENCY", self._rules(res_fqn))

        # 1c. Same-package ViewModel without any import (ProfileViewModel -> SubgroupViewModel)
        res_same_pkg = self._run_synthetic(
            overrides={
                "ru/schedulekemsu/app/presentation/profile/ProfileViewModel.kt": """
                    package ru.schedulekemsu.app.presentation.profile
                    import androidx.lifecycle.ViewModel
                    import ru.schedulekemsu.app.data.profile.ProfileRepository
                    class ProfileViewModel(
                      private val repo: ProfileRepository,
                      private val sub: SubgroupViewModel,
                    ) : ViewModel() { val title: String = "Profile" }
                """
            }
        )
        self.assertIn("VM_NO_VM_DEPENDENCY", self._rules(res_same_pkg))

    # --- Rule 2: data/domain -> presentation/UI ---

    def test_rule2_detects_data_and_domain_reverse_dependencies(self) -> None:
        res_data = self._run_synthetic(
            overrides={
                "ru/schedulekemsu/app/data/auth/AuthRepository.kt": """
                    package ru.schedulekemsu.app.data.auth
                    import ru.schedulekemsu.app.domain.model.AccountIdentity
                    import ru.schedulekemsu.app.presentation.schedule.ScheduleDisplay as DisplayAlias
                    class AuthRepository {
                      fun current(): AccountIdentity? = null
                      fun bad(): DisplayAlias? = null
                    }
                """
            }
        )
        self.assertIn("NO_DATA_DOMAIN_TO_PRESENTATION_UI", self._rules(res_data))

        res_domain = self._run_synthetic(
            overrides={
                "ru/schedulekemsu/app/domain/model/AccountIdentity.kt": """
                    package ru.schedulekemsu.app.domain.model
                    import ru.schedulekemsu.app.Choice
                    data class AccountIdentity(val login: String, val choice: Choice? = null) {
                      fun render() = ru.schedulekemsu.app.ui.auth.LoginScreen {}
                    }
                """
            }
        )
        self.assertIn("NO_DATA_DOMAIN_TO_PRESENTATION_UI", self._rules(res_domain))

    # --- Rule 3: VM -> EiosApi / Room / DAO / LocalData ---

    def test_rule3_detects_vm_direct_infra_via_alias_fqn_and_default_param(self) -> None:
        res_alias = self._run_synthetic(
            overrides={
                "ru/schedulekemsu/app/presentation/auth/AuthViewModel.kt": """
                    package ru.schedulekemsu.app.presentation.auth
                    import androidx.lifecycle.ViewModel
                    import ru.schedulekemsu.app.EiosApi as RawApi
                    class AuthViewModel(private val api: RawApi = error("no")) : ViewModel() {
                      fun submit() = Unit
                    }
                """
            }
        )
        self.assertIn("VM_NO_DIRECT_INFRA", self._rules(res_alias))

        res_dao = self._run_synthetic(
            overrides={
                "ru/schedulekemsu/app/presentation/auth/AuthViewModel.kt": """
                    package ru.schedulekemsu.app.presentation.auth
                    import androidx.lifecycle.ViewModel
                    class AuthViewModel(
                      private val dao: ru.schedulekemsu.app.room.ScheduleDao,
                    ) : ViewModel() { fun submit() = Unit }
                """
            }
        )
        self.assertIn("VM_NO_DIRECT_INFRA", self._rules(res_dao))

        res_local = self._run_synthetic(
            overrides={
                "ru/schedulekemsu/app/presentation/auth/AuthViewModel.kt": """
                    package ru.schedulekemsu.app.presentation.auth
                    import androidx.lifecycle.ViewModel
                    import ru.schedulekemsu.app.LocalData
                    class AuthViewModel(private val local: LocalData) : ViewModel() {
                      fun submit() = Unit
                    }
                """
            }
        )
        self.assertIn("VM_NO_DIRECT_INFRA", self._rules(res_local))

    # --- Rule 4: UI -> infrastructure / VM / NavController ---

    def test_rule4_detects_ui_screen_infrastructure_dependencies(self) -> None:
        res_nav = self._run_synthetic(
            overrides={
                "ru/schedulekemsu/app/ui/auth/AuthScreen.kt": """
                    package ru.schedulekemsu.app.ui.auth
                    import androidx.compose.runtime.Composable
                    import androidx.navigation.NavHostController as Nav
                    @Composable
                    fun LoginScreen(nav: Nav? = null, onSubmit: () -> Unit) { onSubmit() }
                """
            }
        )
        self.assertIn("UI_NO_INFRASTRUCTURE", self._rules(res_nav))
        self.assertIn("VIEWMODEL_AND_NAV_BINDING_POINTS", self._rules(res_nav))

        res_repo = self._run_synthetic(
            overrides={
                "ru/schedulekemsu/app/ui/schedule/ScheduleScreen.kt": """
                    package ru.schedulekemsu.app.ui.schedule
                    import androidx.compose.runtime.Composable
                    @Composable
                    fun ScheduleDestinationScreen(
                      title: String,
                      repo: ru.schedulekemsu.app.data.auth.AuthRepository? = null,
                    ) { title.length }
                """
            }
        )
        self.assertIn("UI_NO_INFRASTRUCTURE", self._rules(res_repo))

    def test_ui_cannot_take_relocated_day_actions(self) -> None:
        result = self._run_synthetic({
            "ru/schedulekemsu/app/presentation/schedule/loading/ScheduleDayActions.kt": """
                package ru.schedulekemsu.app.presentation.schedule.loading
                class ScheduleDayActions
            """,
            "ru/schedulekemsu/app/ui/schedule/Other.kt": """
                package ru.schedulekemsu.app.ui.schedule
                import ru.schedulekemsu.app.presentation.schedule.loading.ScheduleDayActions as Actions
                fun render(actions: Actions) {}
            """,
        })
        self.assertIn("UI_NO_INFRASTRUCTURE", self._rules(result))

    # --- Rule 5: ViewModel & NavController binding points & ownership ---

    def test_rule5_enforces_binding_points_and_scopes(self) -> None:
        # 5a. ExternalScheduleViewModel bound on MainActivity
        res_ext_in_activity = self._run_synthetic(
            overrides={
                "ru/schedulekemsu/app/MainActivity.kt": """
                    package ru.schedulekemsu.app
                    import androidx.activity.ComponentActivity
                    import androidx.lifecycle.ViewModelProvider
                    import ru.schedulekemsu.app.presentation.auth.AuthViewModel
                    import ru.schedulekemsu.app.presentation.profile.ProfileViewModel
                    import ru.schedulekemsu.app.presentation.profile.SubgroupViewModel
                    import ru.schedulekemsu.app.presentation.schedule.external.ExternalScheduleViewModel
                    import ru.schedulekemsu.app.ui.auth.LoginScreen
                    class MainActivity : ComponentActivity() {
                      private val appContainer by lazy { (application as KemsuApplication).appContainer }
                      private val authModel by lazy { ViewModelProvider(this, appContainer.authViewModelFactory)[AuthViewModel::class.java] }
                      private val profileModel by lazy { ViewModelProvider(this, appContainer.profileViewModelFactory)[ProfileViewModel::class.java] }
                      private val subgroupModel by lazy { ViewModelProvider(this, appContainer.subgroupViewModelFactory)[SubgroupViewModel::class.java] }
                      private val badExt by lazy { ViewModelProvider(this, appContainer.externalFactory())[ExternalScheduleViewModel::class.java] }
                      fun render() { LoginScreen(onSubmit = authModel::submit); ScheduleAppNavigation(profileModel, { subgroupModel }) }
                    }
                """
            }
        )
        self.assertIn("VIEWMODEL_AND_NAV_BINDING_POINTS", self._rules(res_ext_in_activity))

        # 5b. Eager SubgroupViewModel (without `by lazy`) in MainActivity
        res_eager_sub = self._run_synthetic(
            overrides={
                "ru/schedulekemsu/app/MainActivity.kt": """
                    package ru.schedulekemsu.app
                    import androidx.activity.ComponentActivity
                    import androidx.lifecycle.ViewModelProvider
                    import ru.schedulekemsu.app.presentation.auth.AuthViewModel
                    import ru.schedulekemsu.app.presentation.profile.ProfileViewModel
                    import ru.schedulekemsu.app.presentation.profile.SubgroupViewModel
                    import ru.schedulekemsu.app.ui.auth.LoginScreen
                    class MainActivity : ComponentActivity() {
                      private val appContainer by lazy { (application as KemsuApplication).appContainer }
                      private val authModel by lazy { ViewModelProvider(this, appContainer.authViewModelFactory)[AuthViewModel::class.java] }
                      private val profileModel by lazy { ViewModelProvider(this, appContainer.profileViewModelFactory)[ProfileViewModel::class.java] }
                      private val subgroupModel = ViewModelProvider(this, appContainer.subgroupViewModelFactory)[SubgroupViewModel::class.java]
                      fun render() { LoginScreen(onSubmit = authModel::submit); ScheduleAppNavigation(profileModel, { subgroupModel }) }
                    }
                """
            }
        )
        self.assertIn("VIEWMODEL_AND_NAV_BINDING_POINTS", self._rules(res_eager_sub))

        # 5c. Activity-scoped VM acquired via FQN ViewModelProvider in ScheduleNavigation
        res_nav_vm = self._run_synthetic(
            overrides={
                "ru/schedulekemsu/app/ScheduleNavigation.kt": """
                    package ru.schedulekemsu.app
                    import androidx.compose.runtime.Composable
                    import androidx.lifecycle.ViewModelProvider
                    import androidx.navigation.NavBackStackEntry
                    import ru.schedulekemsu.app.domain.model.AccountIdentity
                    import ru.schedulekemsu.app.presentation.profile.ProfileViewModel
                    import ru.schedulekemsu.app.presentation.profile.SubgroupViewModel
                    import ru.schedulekemsu.app.presentation.schedule.external.ExternalScheduleViewModel
                    import ru.schedulekemsu.app.ui.schedule.ScheduleDestinationScreen
                    @Composable
                    internal fun ScheduleAppNavigation(
                      profileModel: ProfileViewModel,
                      subgroups: () -> SubgroupViewModel,
                      entry: NavBackStackEntry? = null,
                      account: AccountIdentity? = null,
                      externalFactory: (() -> ViewModelProvider.Factory)? = null,
                    ) {
                      val bad = entry?.let { androidx.lifecycle.ViewModelProvider(it)[ProfileViewModel::class.java] }
                      val ext = entry?.let { ViewModelProvider(it, externalFactory!!())[ExternalScheduleViewModel::class.java] }
                      ScheduleDestinationScreen(title = bad?.title ?: ext?.title ?: "")
                    }
                """
            }
        )
        self.assertIn("VIEWMODEL_AND_NAV_BINDING_POINTS", self._rules(res_nav_vm))

        # 5d. AppContainer sharing containerScope with a ViewModel
        res_shared_scope = self._run_synthetic(
            overrides={
                "ru/schedulekemsu/app/di/AppContainer.kt": _minimal_clean_project()[
                    "ru/schedulekemsu/app/di/AppContainer.kt"
                ].replace(
                    "AuthViewModel(authRepository)",
                    "AuthViewModel(authRepository, containerScope)",
                )
            }
        )
        self.assertIn("VIEWMODEL_AND_NAV_BINDING_POINTS", self._rules(res_shared_scope))

    # --- Rule 6: Single production creation points ---

    def test_rule6_detects_alternative_instantiation_via_alias_fqn_and_same_package(self) -> None:
        # 6a. Same-package instantiation of EiosApi outside AppContainer (no import!)
        res_same_pkg = self._run_synthetic(
            overrides={
                "ru/schedulekemsu/app/SneakyCreator.kt": """
                    package ru.schedulekemsu.app
                    class SneakyCreator { fun make() = EiosApi() }
                """
            }
        )
        self.assertIn("SINGLE_PRODUCTION_CREATION_POINTS", self._rules(res_same_pkg))

        # 6b. Alias instantiation of AuthRepository outside AppContainer
        res_alias = self._run_synthetic(
            overrides={
                "ru/schedulekemsu/app/data/session/LocalSessionRestorer.kt": """
                    package ru.schedulekemsu.app.data.session
                    import ru.schedulekemsu.app.data.auth.AuthRepository as AuthRepo
                    class LocalSessionRestorer { val duplicate = AuthRepo() }
                """
            }
        )
        self.assertIn("SINGLE_PRODUCTION_CREATION_POINTS", self._rules(res_alias))

        # 6c. Direct FQN instantiation of a ViewModel outside AppContainer
        res_vm_ctor = self._run_synthetic(
            overrides={
                "ru/schedulekemsu/app/MainActivity.kt": _minimal_clean_project()[
                    "ru/schedulekemsu/app/MainActivity.kt"
                ].replace(
                    "LoginScreen(onSubmit = authModel::submit)",
                    "val dup = ru.schedulekemsu.app.presentation.profile.SubgroupViewModel(); LoginScreen(onSubmit = authModel::submit)",
                )
            }
        )
        self.assertIn("SINGLE_PRODUCTION_CREATION_POINTS", self._rules(res_vm_ctor))

    # --- Rule 7: Removed legacy symbols ---

    def test_rule7_detects_removed_legacy_symbols_including_two_arg_overload_and_tests(self) -> None:
        res_legacy = self._run_synthetic(
            overrides={
                "ru/schedulekemsu/app/presentation/schedule/ScheduleStateModels.kt": """
                    package ru.schedulekemsu.app.presentation.schedule
                    import ru.schedulekemsu.app.ScheduleViewModel as OldVm
                    data class ScheduleDisplay(val label: String)
                    fun withScheduleRefreshFinished(display: ScheduleDisplay, key: String, token: Long): ScheduleDisplay = display
                    fun badCall(display: ScheduleDisplay) = withScheduleRefreshFinished(display, "k")
                    fun badMember(container: Any) = container.legacyRepository
                    val oldRef: OldVm? = null
                """
            }
        )
        rule7_violations = [v for v in res_legacy.violations if v.rule == "NO_REMOVED_LEGACY_SYMBOLS"]
        deps = " ".join(v.dependency for v in rule7_violations)
        self.assertIn("ScheduleViewModel", deps)
        self.assertIn("withScheduleRefreshFinished(2 args)", deps)
        self.assertIn(".legacyRepository", deps)

        # Valid 3-arg call must NOT trigger Rule 7
        res_valid_3arg = self._run_synthetic(
            overrides={
                "ru/schedulekemsu/app/presentation/schedule/ScheduleStateModels.kt": """
                    package ru.schedulekemsu.app.presentation.schedule
                    data class ScheduleDisplay(val label: String)
                    fun withScheduleRefreshFinished(display: ScheduleDisplay, key: String, token: Long): ScheduleDisplay = display
                    fun goodCall(display: ScheduleDisplay) = withScheduleRefreshFinished(display, "k", 1L)
                """
            }
        )
        self.assertNotIn("NO_REMOVED_LEGACY_SYMBOLS", self._rules(res_valid_3arg))

        # Legacy symbol inside extra test root is also caught
        res_test_legacy = self._run_synthetic(
            extra_legacy_files={
                "ru/schedulekemsu/app/LegacyTest.kt": """
                    package ru.schedulekemsu.app
                    class LegacyTest { val x: ScheduleRepository? = null }
                """
            }
        )
        self.assertIn("NO_REMOVED_LEGACY_SYMBOLS", self._rules(res_test_legacy))

    # --- Rule 8: Package direction, cycles, and narrow exception boundaries ---

    def test_rule8_detects_new_cycles_and_narrow_exception_does_not_hide_new_violations(self) -> None:
        # 8a. New cycle data.auth <-> data.session via FQN without import
        res_cycle = self._run_synthetic(
            overrides={
                "ru/schedulekemsu/app/data/auth/AuthRepository.kt": """
                    package ru.schedulekemsu.app.data.auth
                    import ru.schedulekemsu.app.domain.model.AccountIdentity
                    class AuthRepository(
                      val restorer: ru.schedulekemsu.app.data.session.LocalSessionRestorer? = null,
                    ) { fun current(): AccountIdentity? = null }
                """
            }
        )
        self.assertIn("PACKAGE_DIRECTION_AND_CYCLES", self._rules(res_cycle))

        # 8b. Unexempted root file -> subpackage forms cycle (root is NOT excluded as a whole!)
        res_root = self._run_synthetic(
            overrides={
                "ru/schedulekemsu/app/RootModelLeak.kt": """
                    package ru.schedulekemsu.app
                    import ru.schedulekemsu.app.data.auth.AuthRepository
                    class RootModelLeak(val repo: AuthRepository)
                """
            }
        )
        self.assertIn("PACKAGE_DIRECTION_AND_CYCLES", self._rules(res_root))

        # 8c. Narrow exception on ScheduleDayActions.kt: ScheduleLoadState must NOT hide a NEW symbol from loading!
        res_new_sym = self._run_synthetic(
            overrides={
                "ru/schedulekemsu/app/presentation/schedule/ScheduleDayActions.kt": """
                    package ru.schedulekemsu.app.presentation.schedule
                    import ru.schedulekemsu.app.presentation.schedule.loading.ExtraLoadingHelper
                    import ru.schedulekemsu.app.presentation.schedule.loading.ScheduleLoadState
                    class ScheduleDayActions(val state: ScheduleLoadState, val extra: ExtraLoadingHelper)
                """
            }
        )
        self.assertIn("PACKAGE_DIRECTION_AND_CYCLES", self._rules(res_new_sym))

        # 8d. Narrow exception on ScheduleDayActions.kt must NOT hide another file in presentation.schedule!
        res_other_file = self._run_synthetic(
            overrides={
                "ru/schedulekemsu/app/presentation/schedule/OtherScheduleHelper.kt": """
                    package ru.schedulekemsu.app.presentation.schedule
                    import ru.schedulekemsu.app.presentation.schedule.loading.ScheduleLoadState
                    class OtherScheduleHelper(val state: ScheduleLoadState)
                """
            }
        )
        self.assertIn("PACKAGE_DIRECTION_AND_CYCLES", self._rules(res_other_file))

    # --- Rule 9: KMP portable logic ---

    def test_photo_decoder_allows_only_two_callers_and_bounded_android_api(self) -> None:
        root = "ru/schedulekemsu/app"
        decoder = "ru.schedulekemsu.app.platform.photo.decodeProfileImageBitmap"
        files = {
            f"{root}/platform/photo/ProfileBitmapDecoder.kt": """
                package ru.schedulekemsu.app.platform.photo
                import android.graphics.Bitmap
                import android.graphics.BitmapFactory
                fun decodeProfileImageBitmap(): Bitmap? = null
            """,
        }
        for caller in ("data/local/AndroidPhotoCodec", "ui/profile/ProfileScreen"):
            package = caller.rsplit("/", 1)[0].replace("/", ".")
            files[f"{root}/{caller}.kt"] = (
                f"package ru.schedulekemsu.app.{package}\nimport {decoder}\n"
                "fun image() = decodeProfileImageBitmap()"
            )
        self.assertFalse(self._run_synthetic(files).violations)
        for package, code in (
            ("domain", f"fun image() = {decoder}()"),
            ("presentation", f"import {decoder} as decode\nclass PhotoViewModel {{ val ref = ::decode }}"),
            ("data.profile", f"import {decoder}\nclass PhotoRepository"),
            ("ui.auth", f"import {decoder}\nval ref = ::decodeProfileImageBitmap"),
        ):
            with self.subTest(package=package):
                path = f"{root}/{package.replace('.', '/')}/Other.kt"
                result = self._run_synthetic({**files, path: f"package ru.schedulekemsu.app.{package}\n{code}"})
                self.assertIn("PACKAGE_DIRECTION_AND_CYCLES", self._rules(result))

    def test_photo_decoder_forbids_reverse_edges_and_extra_sdk_types(self) -> None:
        for target in ("android.graphics.Canvas", "androidx.compose.runtime.Composable",
                       "ru.schedulekemsu.app.di.AppContainer", "ru.schedulekemsu.app.data.auth.AuthRepository",
                       "ru.schedulekemsu.app.room.UniversityRoomDatabase", "ru.schedulekemsu.app.ui.auth.LoginScreen",
                       "ru.schedulekemsu.app.EiosApi", "ru.schedulekemsu.app.presentation.auth.AuthViewModel"):
            with self.subTest(target=target):
                result = self._run_synthetic({
                    "ru/schedulekemsu/app/platform/photo/ProfileBitmapDecoder.kt":
                        f"package ru.schedulekemsu.app.platform.photo\nimport {target}\nclass Decoder"
                })
                self.assertIn("PACKAGE_DIRECTION_AND_CYCLES", self._rules(result))

    def test_rule9_detects_platform_leaks_and_keeps_exceptions_narrow(self) -> None:
        # 9a. android.util.Log via FQN in presentation
        res_pres = self._run_synthetic(
            overrides={
                "ru/schedulekemsu/app/presentation/auth/AuthViewModel.kt": """
                    package ru.schedulekemsu.app.presentation.auth
                    import androidx.lifecycle.ViewModel
                    import ru.schedulekemsu.app.data.auth.AuthRepository
                    class AuthViewModel(private val auth: AuthRepository) : ViewModel() {
                      fun submit() { android.util.Log.d("auth", "leak") }
                    }
                """
            }
        )
        self.assertIn("KMP_PORTABLE_NO_PLATFORM", self._rules(res_pres))

        # 9b. Narrow ARCH-11 Bitmap exception on ScheduleModels.kt must NOT hide android.util.Log!
        res_narrow = self._run_synthetic(
            overrides={
                "ru/schedulekemsu/app/ScheduleModels.kt": _minimal_clean_project()[
                    "ru/schedulekemsu/app/ScheduleModels.kt"
                ]
                + "\nfun logLeak() { android.util.Log.d(\"tag\", \"leak\") }\n"
            }
        )
        self.assertIn("KMP_PORTABLE_NO_PLATFORM", self._rules(res_narrow))

        # 9c. AndroidPhotoCodec adapter allows android.util.Base64 ONLY, not android.content.Context!
        res_adapter = self._run_synthetic(
            overrides={
                "ru/schedulekemsu/app/data/local/AndroidPhotoCodec.kt": """
                    package ru.schedulekemsu.app.data.local
                    import android.content.Context
                    import android.util.Base64
                    import ru.schedulekemsu.app.data.profile.PhotoCodec
                    object AndroidPhotoCodec : PhotoCodec {
                      override fun decode(raw: String): ByteArray = Base64.decode(raw, 0)
                      fun bad(context: Context) = context.toString()
                    }
                """
            }
        )
        self.assertIn("KMP_PORTABLE_NO_PLATFORM", self._rules(res_adapter))

    # --- Homonymous symbols & comments/strings (Section 6) ---

    def test_homonymous_non_forbidden_symbols_do_not_trigger_false_positives(self) -> None:
        result = self._run_synthetic(
            overrides={
                "ru/schedulekemsu/app/presentation/auth/HomonymSafe.kt": """
                    package ru.schedulekemsu.app.presentation.auth
                    import com.example.external.EiosApi
                    import com.example.external.ScheduleViewModel
                    private class LocalData(val label: String)
                    private object Log { fun d(tag: String, msg: String) = Unit }
                    class HomonymSafe(
                      private val externalApi: EiosApi,
                      private val local: LocalData,
                      private val unrelated: ScheduleViewModel,
                    ) {
                      fun run(navController: () -> Unit, viewModel: String) {
                        Log.d("safe", viewModel)
                        navController()
                      }
                    }
                """
            }
        )
        self.assertEqual(result.violations, [])

    def test_comments_and_string_literals_are_ignored(self) -> None:
        result = self._run_synthetic(
            overrides={
                "ru/schedulekemsu/app/domain/model/CommentAndStringSafe.kt": '''
                    package ru.schedulekemsu.app.domain.model
                    // import androidx.navigation.NavHostController
                    // ru.schedulekemsu.app.EiosApi()
                    /* Outer comment /* nested ru.schedulekemsu.app.ScheduleRepository */ android.util.Log.d("a", "b") */
                    /**
                     * KDoc mentioning ru.schedulekemsu.app.presentation.auth.AuthViewModel and LocalData().
                     */
                    object CommentAndStringSafe {
                      const val A = "import ru.schedulekemsu.app.LocalData; EiosApi()"
                      const val B = "escaped \\"ru.schedulekemsu.app.ScheduleViewModel\\" quote"
                      val raw = """
                        ru.schedulekemsu.app.EiosApi()
                        android.content.Context
                        androidx.navigation.NavHostController
                        container.legacyRepository
                      """
                      val ch = 'x'
                    }
                '''
            }
        )
        self.assertEqual(result.violations, [])

    # --- Diagnostics, exit codes, and analyzer error safety (Section 6) ---

    def test_cli_exit_codes_and_diagnostic_format(self) -> None:
        with tempfile.TemporaryDirectory() as tmp:
            tmp_path = Path(tmp)
            main_root = tmp_path / "main"
            cfg_path = tmp_path / "rules.json"
            _write_files(main_root, _minimal_clean_project())
            cfg_path.write_text(json.dumps(_minimal_config()), encoding="utf-8")

            # Clean pass -> exit 0
            out = io.StringIO()
            err = io.StringIO()
            with redirect_stdout(out), redirect_stderr(err):
                code = arch.main(["--main-root", str(main_root), "--config", str(cfg_path)])
            self.assertEqual(code, arch.EXIT_OK)
            self.assertIn("Result: PASS", out.getvalue())

            # Violation -> exit 1 with rule, file:line, dependency, and reason
            (main_root / "ru/schedulekemsu/app/domain/model/BadDomain.kt").write_text(
                "package ru.schedulekemsu.app.domain.model\n"
                "fun leak() { android.util.Log.d(\"a\", \"b\") }\n",
                encoding="utf-8",
            )
            out = io.StringIO()
            err = io.StringIO()
            with redirect_stdout(out), redirect_stderr(err):
                code = arch.main(["--main-root", str(main_root), "--config", str(cfg_path)])
            self.assertEqual(code, arch.EXIT_VIOLATIONS)
            report = out.getvalue()
            self.assertIn("[KMP_PORTABLE_NO_PLATFORM]", report)
            self.assertIn("ru/schedulekemsu/app/domain/model/BadDomain.kt:2", report)
            self.assertIn("android.util.Log", report)

            # Analyzer error: missing source root -> exit 2 (never 0!)
            out = io.StringIO()
            err = io.StringIO()
            with redirect_stdout(out), redirect_stderr(err):
                code = arch.main(["--main-root", str(tmp_path / "missing"), "--config", str(cfg_path)])
            self.assertEqual(code, arch.EXIT_ERROR)
            self.assertIn("ARCHITECTURE_CHECK_ERROR", err.getvalue())

            # Analyzer error: malformed JSON -> exit 2
            bad_cfg = tmp_path / "bad.json"
            bad_cfg.write_text("{not valid json", encoding="utf-8")
            out = io.StringIO()
            err = io.StringIO()
            with redirect_stdout(out), redirect_stderr(err):
                code = arch.main(["--main-root", str(main_root), "--config", str(bad_cfg)])
            self.assertEqual(code, arch.EXIT_ERROR)

            # Analyzer error: overly broad exception (directory/wildcard or missing roadmap_task) -> exit 2
            broad_cfg = copy.deepcopy(_minimal_config())
            broad_cfg["exceptions"].append(  # type: ignore[union-attr]
                {
                    "id": "EXC-BROAD",
                    "rule": "KMP_PORTABLE_NO_PLATFORM",
                    "category": "temporary_exception",
                    "file": "ru/schedulekemsu/app/*",
                    "target": "android.util.Log",
                    "reason": "Broad wildcard must be rejected.",
                    "roadmap_task": "I.6.5",
                }
            )
            broad_path = tmp_path / "broad.json"
            broad_path.write_text(json.dumps(broad_cfg), encoding="utf-8")
            out = io.StringIO()
            err = io.StringIO()
            with redirect_stdout(out), redirect_stderr(err):
                code = arch.main(["--main-root", str(main_root), "--config", str(broad_path)])
            self.assertEqual(code, arch.EXIT_ERROR)

    # --- REV-06 regression tests (Package D) ---

    def test_rev06_string_interpolation_detects_code_and_ignores_plain_or_escaped_text(self) -> None:
        # Forbidden: executable expressions inside regular, raw, nested, and simple `$id` templates.
        bad = self._run_synthetic(
            overrides={
                "ru/schedulekemsu/app/domain/model/InterpLeak.kt": '''
                    package ru.schedulekemsu.app.domain.model
                    import ru.schedulekemsu.app.EiosApi
                    fun regular() = "${android.util.Log.d("t", "m")}-${ru.schedulekemsu.app.EiosApi()}"
                    fun raw() = """prefix ${ru.schedulekemsu.app.LocalData()} suffix"""
                    fun nested() = "outer ${"inner ${android.util.Log.e("a", "b")}"}"
                    fun simple() = "$EiosApi"
                '''
            }
        )
        bad_rules = {(v.rule, v.line) for v in bad.violations}
        self.assertIn(("KMP_PORTABLE_NO_PLATFORM", 4), bad_rules)
        self.assertIn(("SINGLE_PRODUCTION_CREATION_POINTS", 4), bad_rules)
        self.assertIn(("SINGLE_PRODUCTION_CREATION_POINTS", 5), bad_rules)
        self.assertIn(("KMP_PORTABLE_NO_PLATFORM", 6), bad_rules)

        # Allowed: plain strings, escaped `\${...}`, `\$id`, `$100`, `${'$'}` in raw string, comments in template.
        safe = self._run_synthetic(
            overrides={
                "ru/schedulekemsu/app/domain/model/InterpSafe.kt": r'''
                    package ru.schedulekemsu.app.domain.model
                    fun safe(item: String): String {
                      val escaped = "\${android.util.Log.d(\"t\", \"m\")} \$EiosApi $100"
                      val rawEscaped = """${'$'}{ru.schedulekemsu.app.EiosApi()}"""
                      val commented = "${ /* ru.schedulekemsu.app.EiosApi() */ item.length }"
                      val plainMember = "$item.EiosApi"
                      return escaped + rawEscaped + commented + plainMember
                    }
                '''
            }
        )
        self.assertEqual(safe.violations, [])

    def test_rev06_constructor_and_factory_callable_references_in_rule6(self) -> None:
        # Forbidden: `::Ctor`, `return ::Ctor`, aliased `::Alias`, factory `AppContainer::create`, FQN `::openApplication`.
        bad = self._run_synthetic(
            overrides={
                "ru/schedulekemsu/app/data/session/LocalSessionRestorer.kt": """
                    package ru.schedulekemsu.app.data.session
                    import ru.schedulekemsu.app.data.auth.AuthRepository
                    import ru.schedulekemsu.app.data.auth.AuthRepository as RepoAlias
                    class LocalSessionRestorer(private val auth: AuthRepository) {
                      fun ctorRef() = ::AuthRepository
                      fun returnRef(): () -> AuthRepository {
                        return ::RepoAlias
                      }
                      fun dbRef() = ru.schedulekemsu.app.room.UniversityRoomDatabase::openApplication
                    }
                """
            }
        )
        rule6 = [v for v in bad.violations if v.rule == "SINGLE_PRODUCTION_CREATION_POINTS"]
        self.assertEqual(len(rule6), 3, rule6)

        # Allowed: `::class`, non-factory method ref `AuthRepository::current`, homonymous external/local `::AuthRepository`.
        safe = self._run_synthetic(
            overrides={
                "ru/schedulekemsu/app/data/session/LocalSessionRestorer.kt": """
                    package ru.schedulekemsu.app.data.session
                    import ru.schedulekemsu.app.data.auth.AuthRepository
                    class LocalSessionRestorer(private val auth: AuthRepository) {
                      fun kclass() = AuthRepository::class
                      fun methodRef() = AuthRepository::current
                      fun boundRef() = auth::current
                    }
                """,
                "ru/schedulekemsu/app/data/session/HomonymRef.kt": """
                    package ru.schedulekemsu.app.data.session
                    import com.example.external.AuthRepository
                    fun externalRef() = ::AuthRepository
                """,
            }
        )
        self.assertEqual(safe.violations, [])

    def test_rev06_binding_ownership_catches_aliases_lazy_bleed_split_provider_and_scope_alias(self) -> None:
        # 1. MainActivity: Vmp alias + eager SubgroupViewModel -> Rule 5 violation.
        vmp_eager = self._run_synthetic(
            overrides={
                "ru/schedulekemsu/app/MainActivity.kt": """
                    package ru.schedulekemsu.app
                    import android.os.Bundle
                    import androidx.activity.ComponentActivity
                    import androidx.lifecycle.ViewModelProvider as Vmp
                    import ru.schedulekemsu.app.presentation.auth.AuthViewModel
                    import ru.schedulekemsu.app.presentation.profile.ProfileViewModel
                    import ru.schedulekemsu.app.presentation.profile.SubgroupViewModel
                    import ru.schedulekemsu.app.ui.auth.LoginScreen
                    class MainActivity : ComponentActivity() {
                      private val appContainer by lazy { (application as KemsuApplication).appContainer }
                      private val authModel by lazy {
                        Vmp(this, appContainer.authViewModelFactory)[AuthViewModel::class.java]
                      }
                      private val profileModel by lazy {
                        Vmp(this, appContainer.profileViewModelFactory)[ProfileViewModel::class.java]
                      }
                      private val subgroupModel =
                        Vmp(this, appContainer.subgroupViewModelFactory)[SubgroupViewModel::class.java]
                      fun render() {
                        LoginScreen(onSubmit = authModel::submit)
                        ScheduleAppNavigation(profileModel, { subgroupModel })
                      }
                    }
                """
            }
        )
        self.assertTrue(
            any(
                v.rule == "VIEWMODEL_AND_NAV_BINDING_POINTS" and "SubgroupViewModel" in v.dependency
                for v in vmp_eager.violations
            )
        )

        # Allowed: Vmp alias inside `by lazy { ... }` passes cleanly.
        vmp_lazy = self._run_synthetic(
            overrides={
                "ru/schedulekemsu/app/MainActivity.kt": """
                    package ru.schedulekemsu.app
                    import android.os.Bundle
                    import androidx.activity.ComponentActivity
                    import androidx.lifecycle.ViewModelProvider as Vmp
                    import ru.schedulekemsu.app.presentation.auth.AuthViewModel
                    import ru.schedulekemsu.app.presentation.profile.ProfileViewModel
                    import ru.schedulekemsu.app.presentation.profile.SubgroupViewModel
                    import ru.schedulekemsu.app.ui.auth.LoginScreen
                    class MainActivity : ComponentActivity() {
                      private val appContainer by lazy { (application as KemsuApplication).appContainer }
                      private val authModel by lazy {
                        Vmp(this, appContainer.authViewModelFactory)[AuthViewModel::class.java]
                      }
                      private val profileModel by lazy {
                        Vmp(this, appContainer.profileViewModelFactory)[ProfileViewModel::class.java]
                      }
                      private val subgroupModel by lazy {
                        Vmp(this, appContainer.subgroupViewModelFactory)[SubgroupViewModel::class.java]
                      }
                      fun render() {
                        LoginScreen(onSubmit = authModel::submit)
                        ScheduleAppNavigation(profileModel, { subgroupModel })
                      }
                    }
                """
            }
        )
        self.assertEqual(vmp_lazy.violations, [])

        # 2. MainActivity: preceding `by lazy { 1 }` must not mask eager SubgroupViewModel.
        lazy_bleed = self._run_synthetic(
            overrides={
                "ru/schedulekemsu/app/MainActivity.kt": """
                    package ru.schedulekemsu.app
                    import android.os.Bundle
                    import androidx.activity.ComponentActivity
                    import androidx.lifecycle.ViewModelProvider
                    import ru.schedulekemsu.app.presentation.auth.AuthViewModel
                    import ru.schedulekemsu.app.presentation.profile.ProfileViewModel
                    import ru.schedulekemsu.app.presentation.profile.SubgroupViewModel
                    import ru.schedulekemsu.app.ui.auth.LoginScreen
                    class MainActivity : ComponentActivity() {
                      private val appContainer by lazy { (application as KemsuApplication).appContainer }
                      private val authModel by lazy {
                        ViewModelProvider(this, appContainer.authViewModelFactory)[AuthViewModel::class.java]
                      }
                      private val profileModel by lazy {
                        ViewModelProvider(this, appContainer.profileViewModelFactory)[ProfileViewModel::class.java]
                      }
                      private val helper by lazy { 1 }
                      private val subgroupModel =
                        ViewModelProvider(this, appContainer.subgroupViewModelFactory)[SubgroupViewModel::class.java]
                      fun render() {
                        LoginScreen(onSubmit = authModel::submit)
                        ScheduleAppNavigation(profileModel, { subgroupModel })
                      }
                    }
                """
            }
        )
        self.assertTrue(
            any(
                v.rule == "VIEWMODEL_AND_NAV_BINDING_POINTS" and "SubgroupViewModel" in v.dependency
                for v in lazy_bleed.violations
            )
        )

        # 3. ScheduleNavigation: split `val p = ViewModelProvider(...)` acquiring ProfileViewModel -> violation;
        #    split provider acquiring ExternalScheduleViewModel -> allowed.
        split_bad = self._run_synthetic(
            overrides={
                "ru/schedulekemsu/app/ScheduleNavigation.kt": """
                    package ru.schedulekemsu.app
                    import androidx.compose.runtime.Composable
                    import androidx.lifecycle.ViewModelProvider as Vmp
                    import androidx.navigation.NavBackStackEntry
                    import androidx.navigation.NavHostController
                    import ru.schedulekemsu.app.domain.model.AccountIdentity
                    import ru.schedulekemsu.app.presentation.profile.ProfileViewModel
                    import ru.schedulekemsu.app.presentation.profile.SubgroupViewModel
                    import ru.schedulekemsu.app.presentation.schedule.external.ExternalScheduleViewModel
                    import ru.schedulekemsu.app.ui.schedule.ScheduleDestinationScreen
                    internal sealed interface ScheduleRoute
                    @Composable
                    internal fun ScheduleAppNavigation(
                      profileModel: ProfileViewModel,
                      subgroups: () -> SubgroupViewModel,
                      entry: NavBackStackEntry? = null,
                      navController: NavHostController? = null,
                      account: AccountIdentity? = null,
                      externalFactory: (() -> Vmp.Factory)? = null,
                    ) {
                      val ext = if (entry != null && externalFactory != null) {
                        val provider = Vmp(entry, externalFactory())
                        val bad = provider.get(ProfileViewModel::class.java)
                        provider[ExternalScheduleViewModel::class.java]
                      } else null
                      ScheduleDestinationScreen(title = ext?.title ?: profileModel.title)
                    }
                """
            }
        )
        self.assertTrue(
            any(
                v.rule == "VIEWMODEL_AND_NAV_BINDING_POINTS" and "ProfileViewModel" in v.dependency
                for v in split_bad.violations
            )
        )

        split_safe = self._run_synthetic(
            overrides={
                "ru/schedulekemsu/app/ScheduleNavigation.kt": """
                    package ru.schedulekemsu.app
                    import androidx.compose.runtime.Composable
                    import androidx.lifecycle.ViewModelProvider as Vmp
                    import androidx.navigation.NavBackStackEntry
                    import androidx.navigation.NavHostController
                    import ru.schedulekemsu.app.domain.model.AccountIdentity
                    import ru.schedulekemsu.app.presentation.profile.ProfileViewModel
                    import ru.schedulekemsu.app.presentation.profile.SubgroupViewModel
                    import ru.schedulekemsu.app.presentation.schedule.external.ExternalScheduleViewModel
                    import ru.schedulekemsu.app.ui.schedule.ScheduleDestinationScreen
                    internal sealed interface ScheduleRoute
                    @Composable
                    internal fun ScheduleAppNavigation(
                      profileModel: ProfileViewModel,
                      subgroups: () -> SubgroupViewModel,
                      entry: NavBackStackEntry? = null,
                      navController: NavHostController? = null,
                      account: AccountIdentity? = null,
                      externalFactory: (() -> Vmp.Factory)? = null,
                    ) {
                      val ext = if (entry != null && externalFactory != null) {
                        val provider = Vmp(entry, externalFactory())
                        provider.get(ExternalScheduleViewModel::class.java)
                      } else null
                      ScheduleDestinationScreen(title = ext?.title ?: profileModel.title)
                    }
                """
            }
        )
        self.assertEqual(split_safe.violations, [])

        # 4. AppContainer: `containerScope` via alias / helper -> violation; fresh scope -> allowed.
        app_base = _minimal_clean_project()["ru/schedulekemsu/app/di/AppContainer.kt"]
        alias_bad = self._run_synthetic(
            overrides={
                "ru/schedulekemsu/app/di/AppContainer.kt": app_base.replace(
                    "AuthViewModel(authRepository)",
                    "run { val s1 = containerScope; val s2 = s1; AuthViewModel(authRepository, scope = s2) }",
                )
            }
        )
        self.assertTrue(
            any(
                v.rule == "VIEWMODEL_AND_NAV_BINDING_POINTS" and "s2" in v.dependency
                for v in alias_bad.violations
            )
        )
        alias_safe = self._run_synthetic(
            overrides={
                "ru/schedulekemsu/app/di/AppContainer.kt": app_base.replace(
                    "AuthViewModel(authRepository)",
                    "run { val s = viewModelScopeFactory(); AuthViewModel(authRepository, scope = s) }",
                )
            }
        )
        self.assertEqual(alias_safe.violations, [])

    def test_rev06_wildcard_imports_do_not_misresolve_stdlib_types_and_detect_known_apis(self) -> None:
        # Forbidden wildcard import in UI catches both wildcard import and lowercase `viewModel()`,
        # without misresolving `String` or `List` to `androidx.lifecycle.viewmodel.compose.String`.
        bad = self._run_synthetic(
            overrides={
                "ru/schedulekemsu/app/ui/auth/WildcardUi.kt": """
                    package ru.schedulekemsu.app.ui.auth
                    import androidx.compose.runtime.Composable
                    import androidx.lifecycle.viewmodel.compose.*
                    @Composable
                    fun BadScreen(title: String, items: List<Int>) {
                      val vm = viewModel()
                    }
                """
            }
        )
        deps = [v.dependency for v in bad.violations]
        self.assertFalse(any("String" in d or "List" in d for d in deps), deps)
        self.assertTrue(any("androidx.lifecycle.viewmodel.compose.viewModel" in d for d in deps), deps)

        # Allowed: multiple benign external wildcards do not fabricate arbitrary FQNs.
        safe = self._run_synthetic(
            overrides={
                "ru/schedulekemsu/app/ui/auth/SafeWildcards.kt": """
                    package ru.schedulekemsu.app.ui.auth
                    import androidx.compose.foundation.layout.*
                    import androidx.compose.runtime.Composable
                    import com.example.external.*
                    @Composable
                    fun SafeScreen(title: String, items: List<Int>, custom: UnknownExternalType) = Unit
                """
            }
        )
        self.assertEqual(safe.violations, [])

    def test_rev06_scoped_nested_and_local_declarations_prevent_shadowing_and_false_positives(self) -> None:
        # Forbidden: nested `UnrelatedHolder.SubgroupViewModel` must NOT shadow same-package VM in `ProfileViewModel`.
        nested_bypass = self._run_synthetic(
            overrides={
                "ru/schedulekemsu/app/presentation/profile/ProfileViewModel.kt": """
                    package ru.schedulekemsu.app.presentation.profile
                    import androidx.lifecycle.ViewModel
                    import ru.schedulekemsu.app.data.profile.ProfileRepository
                    class UnrelatedHolder {
                      class SubgroupViewModel
                    }
                    class ProfileViewModel(
                      private val repo: ProfileRepository,
                      val leaked: SubgroupViewModel,
                    ) : ViewModel() {
                      val title: String = "Profile"
                    }
                """
            }
        )
        self.assertTrue(
            any(
                v.rule == "VM_NO_VM_DEPENDENCY" and "SubgroupViewModel" in v.dependency
                for v in nested_bypass.violations
            )
        )

        # Allowed: nested type inside its OWN enclosing class or qualified `UnrelatedHolder.SubgroupViewModel`.
        nested_safe = self._run_synthetic(
            overrides={
                "ru/schedulekemsu/app/presentation/profile/ProfileViewModel.kt": """
                    package ru.schedulekemsu.app.presentation.profile
                    import androidx.lifecycle.ViewModel
                    import ru.schedulekemsu.app.data.profile.ProfileRepository
                    class UnrelatedHolder {
                      class SubgroupViewModel
                    }
                    class ProfileViewModel(
                      private val repo: ProfileRepository,
                      val ok: UnrelatedHolder.SubgroupViewModel,
                    ) : ViewModel() {
                      class LocalAlias
                      fun helper(value: LocalAlias) = value
                      val title: String = "Profile"
                    }
                """
            }
        )
        self.assertEqual(nested_safe.violations, [])

        # Allowed: annotated parameter homonym (same-package name, no forbidden import).
        annotated_safe = self._run_synthetic(
            overrides={
                "ru/schedulekemsu/app/presentation/profile/AnnotatedParam.kt": """
                    package ru.schedulekemsu.app.presentation.profile
                    fun check(@Suppress("UNUSED") SubgroupViewModel: String): Int = SubgroupViewModel.length
                """
            }
        )
        self.assertEqual(annotated_safe.violations, [])

        # Forbidden: type position `: SubgroupViewModel` on an annotated parameter is still caught.
        annotated_bad = self._run_synthetic(
            overrides={
                "ru/schedulekemsu/app/presentation/profile/AnnotatedParam.kt": """
                    package ru.schedulekemsu.app.presentation.profile
                    fun leak(@Suppress("UNUSED") SubgroupViewModel: SubgroupViewModel) = Unit
                """
            }
        )
        self.assertTrue(any(v.rule == "VM_NO_VM_DEPENDENCY" for v in annotated_bad.violations))

        # Forbidden: local class / anonymous object extending ViewModel inside function body.
        local_vm = self._run_synthetic(
            overrides={
                "ru/schedulekemsu/app/presentation/profile/LocalVm.kt": """
                    package ru.schedulekemsu.app.presentation.profile
                    import androidx.lifecycle.ViewModel
                    fun makeLocal() {
                      class HiddenVm : ViewModel()
                      val a = HiddenVm()
                      val b = object : ViewModel() {}
                    }
                """
            }
        )
        rule6_local = [v for v in local_vm.violations if v.rule == "SINGLE_PRODUCTION_CREATION_POINTS"]
        self.assertEqual(len(rule6_local), 2, rule6_local)

    def test_rev06_package_exception_does_not_mask_new_direct_cross_package_symbol_cycle(self) -> None:
        cfg_with_arch08 = copy.deepcopy(_minimal_config())
        cfg_with_arch08["exceptions"].append(  # type: ignore[union-attr]
            {
                "id": "EXC-ARCH08-05",
                "rule": "PACKAGE_DIRECTION_AND_CYCLES",
                "category": "temporary_exception",
                "issue": "ARCH-08",
                "roadmap_task": "I.6.5",
                "file": "ru/schedulekemsu/app/presentation/schedule/ScheduleDayActions.kt",
                "from_package": "ru.schedulekemsu.app.presentation.schedule",
                "to_package": "ru.schedulekemsu.app.presentation.schedule.loading",
                "symbols": ["ru.schedulekemsu.app.presentation.schedule.loading.ScheduleLoadState"],
                "reason": "Temporary ARCH-08 package exception for ScheduleDayActions -> ScheduleLoadState.",
            }
        )

        # Allowed: one-way cross-package symbol chain (ScheduleDayActions -> ScheduleLoadState -> ScheduleStateModel)
        # plus same-package helper references.
        safe = self._run_synthetic(
            overrides={
                "ru/schedulekemsu/app/presentation/schedule/ScheduleStateModel.kt": """
                    package ru.schedulekemsu.app.presentation.schedule
                    data class ScheduleStateModel(val day: Int)
                """,
                "ru/schedulekemsu/app/presentation/schedule/ScheduleDayActions.kt": """
                    package ru.schedulekemsu.app.presentation.schedule
                    import ru.schedulekemsu.app.presentation.schedule.loading.ScheduleLoadState
                    class ScheduleDayActions(val loadState: ScheduleLoadState, val model: ScheduleStateModel)
                """,
                "ru/schedulekemsu/app/presentation/schedule/loading/ScheduleLoadState.kt": """
                    package ru.schedulekemsu.app.presentation.schedule.loading
                    import ru.schedulekemsu.app.presentation.schedule.ScheduleStateModel
                    class ScheduleLoadState(val model: ScheduleStateModel)
                """,
            },
            config_override=cfg_with_arch08,
        )
        self.assertEqual(safe.violations, [])

        # Forbidden: direct cross-package class cycle ScheduleLoadState -> ScheduleDayActions is caught even under EXC-ARCH08-05.
        bad = self._run_synthetic(
            overrides={
                "ru/schedulekemsu/app/presentation/schedule/ScheduleDayActions.kt": """
                    package ru.schedulekemsu.app.presentation.schedule
                    import ru.schedulekemsu.app.presentation.schedule.loading.ScheduleLoadState
                    class ScheduleDayActions(val loadState: ScheduleLoadState)
                """,
                "ru/schedulekemsu/app/presentation/schedule/loading/ScheduleLoadState.kt": """
                    package ru.schedulekemsu.app.presentation.schedule.loading
                    import ru.schedulekemsu.app.presentation.schedule.ScheduleDayActions
                    class ScheduleLoadState(val backRef: ScheduleDayActions? = null)
                """,
            },
            config_override=cfg_with_arch08,
        )
        self.assertTrue(
            any(
                v.rule == "PACKAGE_DIRECTION_AND_CYCLES"
                and "Direct cross-package symbol cycle" in v.reason
                for v in bad.violations
            ),
            bad.violations,
        )

    # --- Real repository sanity test ---

    def test_real_repository_passes_with_no_unused_exceptions(self) -> None:
        main_root = REPO_ROOT / "app/src/main/java"
        cfg_path = REPO_ROOT / "config/architecture/rules.json"
        if not main_root.exists() or not cfg_path.exists():
            self.skipTest("Repository paths unavailable")
        cfg = arch.load_config(cfg_path)
        result = arch.analyze_source_tree(
            main_root=main_root,
            config=cfg,
            extra_legacy_roots=[
                REPO_ROOT / "app/src/test/java",
                REPO_ROOT / "app/src/testShared/java",
                REPO_ROOT / "app/src/androidTest/java",
            ],
        )
        self.assertEqual(result.violations, [])
        self.assertEqual(result.all_exception_ids - result.used_exception_ids, set())
        self.assertEqual(len(result.viewmodels_discovered), 8)


if __name__ == "__main__":
    unittest.main()
