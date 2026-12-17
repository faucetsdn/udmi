"""
Unit tests for the `DiscoveryManager` class.

This module tests the `DiscoveryManager` in isolation by mocking the
Device, Dispatcher, and LocalnetManager/Providers.
"""

import json
import logging
from unittest.mock import MagicMock
from unittest.mock import patch

import pytest

from src.udmi.core.managers.base_manager import BaseManager
from src.udmi.core.managers.discovery_manager import DiscoveryManager
from src.udmi.core.managers.localnet_manager import LocalnetManager
from src.udmi.core.managers.providers.family_provider import FamilyProvider
from src.udmi.core.messaging.message_dispatcher import MessageDispatcher
from udmi.schema import Config
from udmi.schema import DiscoveryConfig
from udmi.schema import DiscoveryEvents
from udmi.schema import DiscoveryUploads
from udmi.schema import Entry
from udmi.schema import Enumerations
from udmi.schema import FamilyDiscoveryConfig
from udmi.schema import State


# pylint: disable=redefined-outer-name,protected-access

@pytest.fixture
def mock_dispatcher():
    """Mocks the MessageDispatcher."""
    dispatcher = MagicMock()
    return dispatcher


@pytest.fixture
def mock_localnet():
    """Mocks the LocalnetManager."""
    localnet = MagicMock(spec=LocalnetManager)
    localnet.get_registered_families.return_value = ["bacnet", "ethernet"]
    return localnet


@pytest.fixture
def mock_device(mock_localnet):
    """Mocks the parent Device object."""
    device = MagicMock()
    device.get_manager.return_value = mock_localnet
    return device


@pytest.fixture
def manager(mock_device, mock_dispatcher):
    """Returns an initialized DiscoveryManager wired to mocks."""
    mgr = DiscoveryManager()
    mgr.set_device_context(device=mock_device, dispatcher=mock_dispatcher)
    return mgr


@pytest.fixture
def mock_provider():
    """Returns a mock FamilyProvider."""
    return MagicMock(spec=FamilyProvider)


def test_handle_config_triggers_enumeration(manager, mock_dispatcher,
    mock_localnet):
    """
    Verifies that if config.discovery.enumerations is present, the manager
    publishes a discovery event with capabilities.
    """
    mock_localnet.get_registered_families.return_value = ["bacnet", "ethernet"]

    config = Config(
        discovery=DiscoveryConfig(enumerations=Enumerations())
    )

    manager.handle_config(config)

    mock_dispatcher.publish_event.assert_called_once()
    call_args = mock_dispatcher.publish_event.call_args

    args, _ = call_args
    channel = args[0]
    event = args[1]

    assert channel == "events/discovery"
    assert isinstance(event, DiscoveryEvents)
    assert "bacnet" in event.families
    assert "ethernet" in event.families


def test_scheduled_scan_trigger(manager, mock_localnet, mock_provider):
    """
    Verifies that _check_scheduled_scans triggers a scan if the interval has passed.
    """
    family_name = "test_fam"
    mock_localnet.get_registered_families.return_value = [family_name]
    mock_localnet.get_provider.return_value = mock_provider

    fam_config = FamilyDiscoveryConfig(scan_interval_sec=60)
    manager._config = DiscoveryConfig(families={family_name: fam_config})

    manager._last_scan_times[family_name] = 0

    with patch("threading.Thread") as mock_thread_cls:
        manager._check_scheduled_scans()

        mock_thread_cls.assert_called_once()
        call_kwargs = mock_thread_cls.call_args.kwargs
        assert call_kwargs['args'][0] == family_name
        assert call_kwargs['args'][1] == mock_provider


def test_handle_discovery_command(manager, mock_localnet, mock_provider):
    """
    Verifies that the 'discovery' command triggers an immediate scan.
    """
    mock_localnet.get_provider.return_value = mock_provider

    payload = {"families": ["bacnet"]}

    with patch("threading.Thread") as mock_thread_cls:
        manager.handle_command("discovery", payload)

        mock_thread_cls.assert_called_once()
        call_kwargs = mock_thread_cls.call_args.kwargs
        assert call_kwargs['args'][0] == "bacnet"


def test_scan_execution_flow(manager, mock_provider, mock_dispatcher):
    """
    Verifies the _run_scan logic:
    1. Calls provider.start_scan.
    2. Provider calls callback.
    3. Manager publishes event.
    """
    family = "bacnet"

    def side_effect_start_scan(_config, callback):
        event = DiscoveryEvents(addr="1234")
        callback("scan_id_1", event)

    mock_provider.start_scan.side_effect = side_effect_start_scan

    manager._run_scan(family, mock_provider)

    mock_provider.start_scan.assert_called_once()

    mock_dispatcher.publish_event.assert_called_once()

    args, _kwargs = mock_dispatcher.publish_event.call_args
    assert args[0] == "events/discovery"

    assert args[2] == "scan_id_1"
    assert args[1].addr == "1234"


def test_scan_exception_handling(manager, mock_provider, caplog):
    """
    Verifies that if provider.start_scan raises an exception, it is caught
    and logged.
    """
    mock_provider.start_scan.side_effect = RuntimeError("Scan Crash")

    with caplog.at_level(logging.ERROR):
        manager._run_scan("bacnet", mock_provider)

    assert "Scan failed for 'bacnet'" in caplog.text
    assert "Scan Crash" in caplog.text


def test_active_scan_state_update(manager):
    """
    Verifies that the discovery state reflects active scanning.
    """
    family = "bacnet"

    manager._update_family_state(family, active=True)
    state = State()
    manager.update_state(state)

    fam_state = state.discovery.families[family]
    assert getattr(fam_state, 'active') is True

    manager._update_family_state(family, active=False)
    state_after = State()
    manager.update_state(state_after)
    assert getattr(state_after.discovery.families[family], 'active') is False


def test_stop_cancels_providers(manager, mock_provider):
    """
    Verifies that manager.stop() calls stop_scan() on active providers.
    """
    manager._active_providers.append(mock_provider)

    with patch.object(BaseManager, "stop"):
        manager.stop()

    mock_provider.stop_scan.assert_called_once()
    assert len(manager._active_providers) == 0


def test_publish_upload_routes_to_uploads_topic(manager, mock_dispatcher):
    """Verifies publish_upload routes to uploads/<subfolder>/<subset_key>."""
    upload = DiscoveryUploads(
        generation="2026-08-21T00:00:00Z",
        family="bacnet",
        event_no=1,
        data="AAAA",
    )

    manager.publish_upload(upload, "discovery", subset_key="bacnet_trace")
    manager.publish_upload(
        upload, "blobset", subset_key="_iot_system", wait=True, timeout=5.0
    )

    assert mock_dispatcher.publish_upload.call_args_list[0].args == (
        "uploads/discovery/bacnet_trace", upload, None
    )
    assert mock_dispatcher.publish_upload.call_args_list[0].kwargs == {
        "wait": False, "timeout": 10.0
    }
    assert mock_dispatcher.publish_upload.call_args_list[1].args == (
        "uploads/blobset/_iot_system", upload, None
    )
    assert mock_dispatcher.publish_upload.call_args_list[1].kwargs == {
        "wait": True, "timeout": 5.0
    }


@pytest.mark.parametrize(
    "bad_key", ["", None, "../bad", "BadKey", "__double", "1bad", "bad-key"]
)
def test_publish_upload_rejects_invalid_subset_key(
    manager, mock_dispatcher, bad_key
):
    """Verifies publish_upload enforces Envelope.subSetKey pattern."""
    upload = DiscoveryUploads(
        generation="2026-08-21T00:00:00Z",
        family="bacnet",
        event_no=1,
        data="AAAA",
    )

    with pytest.raises(ValueError, match="Invalid upload subset_key"):
        manager.publish_upload(upload, "discovery", subset_key=bad_key)

    mock_dispatcher.publish_upload.assert_not_called()


@pytest.mark.parametrize(
    "bad_subfolder", ["", None, "bad/sub", "BadSub", "+", "#", "1bad", "a-b"]
)
def test_publish_upload_rejects_invalid_subfolder(
    manager, mock_dispatcher, bad_subfolder
):
    """Verifies publish_upload validates subfolder against ^[a-z][a-z0-9_]*$."""
    upload = DiscoveryUploads(
        generation="2026-08-21T00:00:00Z",
        family="bacnet",
        event_no=1,
        data="AAAA",
    )

    with pytest.raises(ValueError, match="Invalid upload subfolder"):
        manager.publish_upload(upload, bad_subfolder, subset_key="bacnet")

    mock_dispatcher.publish_upload.assert_not_called()


def test_publish_upload_strips_null_fields_through_real_dispatcher():
    """Verifies real MessageDispatcher serialization omits JSON null fields."""
    mock_mqtt = MagicMock()
    dispatcher = MessageDispatcher(mock_mqtt, lambda: None, lambda _rc: None)
    mgr = DiscoveryManager()
    mgr.set_device_context(MagicMock(), dispatcher)

    chunk = DiscoveryUploads(
        generation="2026-08-21T00:00:00Z",
        family="bacnet",
        event_no=1,
        data="AAAA",
    )
    eof = DiscoveryUploads(
        generation="2026-08-21T00:00:00Z",
        family="bacnet",
        event_no=-2,
        sha256="a" * 64,
    )
    abort = DiscoveryUploads(
        generation="2026-08-21T00:00:00Z",
        family="bacnet",
        event_no=-1,
        status=Entry(
            category="discovery.family",
            level=500,
            message="boom",
            timestamp="2026-08-21T00:00:00Z",
        ),
    )

    mgr.publish_upload(chunk, "discovery", subset_key="bacnet")
    mgr.publish_upload(eof, "discovery", subset_key="bacnet", wait=True)
    mgr.publish_upload(abort, "discovery", subset_key="bacnet", wait=True)

    published = [
        json.loads(call.args[1]) for call in mock_mqtt.publish.call_args_list
    ]
    assert "sha256" not in published[0] and "status" not in published[0]
    assert published[0]["data"] == "AAAA"
    assert mock_mqtt.publish.call_args_list[0].kwargs == {
        "wait": False, "raise_on_error": True, "timeout": 10.0
    }
    assert "data" not in published[1] and "status" not in published[1]
    assert published[1]["sha256"] == "a" * 64
    assert mock_mqtt.publish.call_args_list[1].kwargs["wait"] is True
    assert "data" not in published[2] and "sha256" not in published[2]
    assert published[2]["status"]["level"] == 500
    assert mock_mqtt.publish.call_args_list[2].kwargs["wait"] is True


def test_publish_upload_propagates_client_errors_and_timeouts():
    """Verifies publish_upload propagates transport errors and wait timeouts."""
    from udmi.core.messaging.mqtt_messaging_client import (  # pylint: disable=import-outside-toplevel
        MqttMessagingClient,
    )

    mock_mqtt = MagicMock()
    mock_mqtt.publish.side_effect = RuntimeError("broker disconnected")
    dispatcher = MessageDispatcher(mock_mqtt, lambda: None, lambda _rc: None)
    mgr = DiscoveryManager()
    mgr.set_device_context(MagicMock(), dispatcher)
    chunk = DiscoveryUploads(
        generation="2026-08-21T00:00:00Z",
        family="bacnet",
        event_no=1,
        data="AAAA",
    )
    with pytest.raises(RuntimeError, match="broker disconnected"):
        mgr.publish_upload(chunk, "discovery", subset_key="bacnet")

    # Verify MqttMessagingClient.publish raises on non-zero rc and wait timeout
    paho_mock = MagicMock()
    client = MqttMessagingClient.__new__(MqttMessagingClient)
    client._mqtt_client = paho_mock
    client._topic_prefix_str = "/r/reg/d"

    bad_info = MagicMock(rc=4)
    paho_mock.publish.return_value = bad_info
    with pytest.raises(RuntimeError, match="rc=4"):
        client.publish(
            "uploads/discovery/bacnet",
            "{}",
            device_id="DEV-1",
            raise_on_error=True,
        )

    timeout_info = MagicMock(rc=0)
    timeout_info.is_published.return_value = False
    paho_mock.publish.return_value = timeout_info
    with pytest.raises(TimeoutError, match="timed out"):
        client.publish(
            "uploads/discovery/bacnet",
            "{}",
            device_id="DEV-1",
            wait=True,
            raise_on_error=True,
            timeout=0.5,
        )
    timeout_info.wait_for_publish.assert_called_once_with(timeout=0.5)
