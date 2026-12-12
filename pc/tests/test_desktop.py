"""Run Tk on its own main thread, separate from the gateway's ASR workers."""

from pathlib import Path
import subprocess
import sys

import pytest


@pytest.mark.skipif(sys.platform != "win32", reason="Windows desktop only")
@pytest.mark.parametrize("case", [
    "test_permissions_and_invite_invalidation",
    "test_revoke_only_selected_peer_if_list_changes_during_confirmation",
    "test_second_launch_wakes_owner_before_loading_user_state",
    "test_p2p_conflict_has_port_and_allows_retry",
    "test_frozen_paths_and_startup",
])
def test_desktop(case):
    # Some gateway tests collect garbage on a worker. Tcl interpreters and Tk
    # variables may only be finalized on the thread that created the window.
    script = Path(__file__).with_name("desktop_cases.py")
    result = subprocess.run(
        [sys.executable, "-B", "-m", "pytest", "-q", "--noconftest", "-p", "no:cacheprovider",
         "-W", "error::pytest.PytestUnraisableExceptionWarning", f"{script}::{case}"],
        stdout=subprocess.PIPE, stderr=subprocess.STDOUT, text=True, timeout=60,
        errors="replace",
    )
    assert result.returncode == 0, result.stdout
