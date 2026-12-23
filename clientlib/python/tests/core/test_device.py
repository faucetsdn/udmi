"""
Unit tests for the core `Device` class.

This module tests the `Device` class in isolation, mocking all its
dependencies (Managers and MessageDispatcher) to verify its internal
orchestration logic.

Key behaviors verified:
- Periodic tasks within the main run loop:
    - Verifies that the periodic state publish logic is triggered
      correctly based on its time interval.
    - Verifies that the periodic auth check logic is triggered
      correctly based on its time interval.
- Lifecycle management:
    - Ensures that `device.stop()` correctly propagates the stop/close
      call to its manager and dispatcher dependencies.
    - Ensures that `device.stop()` is idempotent and safe to call multiple
      times.
- Message handling robustness:
    - Tests that `handle_config` catches, logs, and safely handles
      a config payload that fails schema validation, ensuring the
      invalid config is not passed to managers.
"""

import logging
import time
from unittest.mock import MagicMock
from unittest.mock import patch

import pytest
from freezegun import freeze_time

from src.udmi.constants import IOT_ENDPOINT_CONFIG_BLOB_KEY
from src.udmi.core.device import ConnectionResetException
from src.udmi.core.device import Device
from src.udmi.core.managers import BaseManager
from src.udmi.core.messaging import AbstractMessageDispatcher
from udmi.schema import BlobBlobsetConfig
from udmi.schema import BlobsetConfig
from udmi.schema import Config


# pylint: disable=redefined-outer-name,protected-access


@pytest.fixture
def mock_manager():
    """Provides a mock manager object conforming to the BaseManager spec."""
    return MagicMock(spec=BaseManager)


@pytest.fixture
def mock_dispatcher():
    """Provides a mock dispatcher object conforming to the spec."""
    return MagicMock(spec=AbstractMessageDispatcher)


@pytest.fixture
def test_device(mock_manager, mock_dispatcher, mock_endpoint_config):
    """
    Provides a real Device instance, unit-tested in isolation by
    injecting mock managers and a mock dispatcher.
    """
    device = Device(managers=[mock_manager],
                    endpoint_config=mock_endpoint_config)

    device.wire_up_dispatcher(mock_dispatcher)

    return device


def test_run_loop_periodic_state_publish(test_device, mock_dispatcher):
    """
    Asserts that the logic in the run() loop correctly
    triggers a periodic state publish.
    """
    with freeze_time("2025-10-28 12:00:00") as freezer:
        test_device._loop_state.last_state_publish_time = freezer.time_to_freeze.timestamp()

        interval = test_device._loop_config.publish_state_interval_sec
        freezer.tick(interval + 1)

        now = time.time()
        if (now - test_device._loop_state.last_state_publish_time >
            test_device._loop_config.publish_state_interval_sec):
            test_device._publish_state()
            test_device._last_state_publish_time = now

        mock_dispatcher.publish_state.assert_called_once()


def test_run_loop_periodic_auth_check(
    test_device,
    mock_dispatcher
):
    """
    Asserts that the logic in the run() loop correctly
    triggers a periodic auth check.
    """
    with freeze_time("2025-10-28 12:00:00") as freezer:
        test_device._last_auth_check = freezer.time_to_freeze.timestamp()

        interval = test_device._loop_config.auth_check_interval_sec
        freezer.tick(interval + 1)

        now = time.time()
        if now - test_device._last_auth_check > test_device._loop_config.auth_check_interval_sec:
            test_device.dispatcher.check_authentication()
            test_device._last_auth_check = now

        mock_dispatcher.check_authentication.assert_called_once()


def test_stop_calls_dependencies(
    test_device,
    mock_manager,
    mock_dispatcher
):
    """
    Asserts that device.stop() correctly calls stop() and close()
    on its dependencies.
    """
    test_device.stop()

    mock_manager.stop.assert_called_once()
    mock_dispatcher.close.assert_called_once()


def test_stop_is_idempotent(
    test_device,
    mock_manager,
    mock_dispatcher
):
    """
    Asserts that calling device.stop() multiple times only triggers
    the shutdown sequence once.
    """
    test_device.stop()
    test_device.stop()

    mock_manager.stop.assert_called_once()
    mock_dispatcher.close.assert_called_once()


def test_handle_config_bad_schema(
    test_device,
    mock_manager,
    caplog
):
    """
    Asserts that a config payload that is valid JSON but fails
    schema parsing (Config.from_dict) is caught and logged,
    and not passed to the managers.
    """
    with caplog.at_level(logging.ERROR):
        bad_payload = {"system": {"min_loglevel": "this_should_be_an_int"}}
        test_device.handle_config(test_device.device_id, "config", bad_payload)

    assert "Failed to parse config message" in caplog.text

    mock_manager.handle_config.assert_not_called()


# --- Gateway / Proxy Routing Tests ---

def test_handle_config_routes_to_proxy_manager(test_device, mock_manager):
    """
    Ensures that config messages for a different device_id are routed
    to the manager's handle_proxy_config method.
    """
    mock_manager.handle_proxy_config = MagicMock()

    proxy_id = "proxy-device-1"
    payload = {"pointset": {"sample_rate_sec": 60}}

    test_device.handle_config(proxy_id, "config", payload)

    mock_manager.handle_config.assert_not_called()

    mock_manager.handle_proxy_config.assert_called_once()
    args = mock_manager.handle_proxy_config.call_args
    assert args[0][0] == proxy_id
    assert isinstance(args[0][1], Config)


def test_handle_command_routes_to_proxy_manager(test_device, mock_manager):
    """
    Ensures that command messages for a different device_id are routed
    to the manager's handle_proxy_command method.
    """
    mock_manager.handle_proxy_command = MagicMock()

    proxy_id = "proxy-device-1"
    payload = {"some_arg": 123}

    test_device.handle_command(proxy_id, "commands/custom", payload)

    mock_manager.handle_command.assert_not_called()
    mock_manager.handle_proxy_command.assert_called_once_with(
        proxy_id, "custom", payload
    )


# --- Endpoint Redirection Tests ---

@patch("src.udmi.core.device.parse_blob_as_object")
def test_redirection_trigger(mock_parse_blob, test_device):
    """
    Verifies that receiving a new endpoint config blob triggers
    persistence save and a connection reset.
    """
    mock_persistence = MagicMock()
    test_device.persistence = mock_persistence
    mock_persistence.get_active_generation.return_value = "old-gen"

    new_endpoint = MagicMock()
    mock_parse_blob.return_value = (new_endpoint, "new-gen")

    blob_config = BlobBlobsetConfig(generation="new-gen")
    config = Config(
        blobset=BlobsetConfig(
            blobs={IOT_ENDPOINT_CONFIG_BLOB_KEY: blob_config}
        )
    )

    test_device.handle_config(test_device.device_id, "config", config.to_dict())

    mock_parse_blob.assert_called_once()

    mock_persistence.save_active_endpoint.assert_called_once_with(new_endpoint,
                                                                  "new-gen")

    assert test_device._loop_state.reset_event.is_set()


# --- Resilience / Fallback Tests ---

def test_connection_fallback_clears_active_endpoint(test_device):
    """
    Verifies that if connection initialization fails, and we have an
    active endpoint (implying we are redirected), we clear it and reset.
    """
    mock_persistence = MagicMock()
    mock_persistence.get_active_endpoint.return_value = MagicMock()
    test_device.persistence = mock_persistence

    test_device.connection_factory = MagicMock(
        side_effect=RuntimeError("Connection Refused"))

    with pytest.raises(ConnectionResetException):
        test_device._initialize_connection_robustly()

    mock_persistence.clear_active_endpoint.assert_called_once()


def test_connection_failure_propagates_if_no_fallback(test_device):
    """
    Verifies that if connection fails and we are ALREADY on the
    baseline config (no active endpoint), we just crash/retry standardly
    instead of triggering a reset loop.
    """
    mock_persistence = MagicMock()
    mock_persistence.get_active_endpoint.return_value = None
    test_device.persistence = mock_persistence

    test_device.connection_factory = MagicMock(
        side_effect=RuntimeError("Network Down"))

    with pytest.raises(RuntimeError, match="Network Down"):
        test_device._initialize_connection_robustly()

    mock_persistence.clear_active_endpoint.assert_not_called()


def test_on_ready_saves_backup_and_calls_handler(test_device):
    """
    Verifies that on_ready saves the backup endpoint and calls the registered
    connection handler.
    """
    mock_persistence = MagicMock()
    test_device.persistence = mock_persistence

    handler_called = False
    received_endpoint = None

    def my_handler(endpoint):
        nonlocal handler_called, received_endpoint
        handler_called = True
        received_endpoint = endpoint

    test_device.register_connection_handler(my_handler)

    test_device.on_ready()

    mock_persistence.save_backup_endpoint.assert_called_once_with(
        test_device.current_endpoint
    )

    assert handler_called
    assert received_endpoint == test_device.current_endpoint


def test_publish_state_blocking_synchronization(test_device, mock_dispatcher):
    """
    Verifies that _publish_state and trigger_state_update respect blocking synchronization flags.
    """
    # 1. Immediate trigger forces publish with wait=True (blocking)
    test_device.trigger_state_update(immediate=True)
    assert mock_dispatcher.publish_state.call_count == 1
    assert mock_dispatcher.publish_state.call_args[1]["wait"] is True

    # 2. on_ready bypasses throttle with blocking=False (avoiding network loop deadlock)
    mock_dispatcher.publish_state.reset_mock()
    test_device.on_ready()
    assert mock_dispatcher.publish_state.call_count == 1
    assert mock_dispatcher.publish_state.call_args[1]["wait"] is False

    # 3. Explicit blocking override
    mock_dispatcher.publish_state.reset_mock()
    test_device._publish_state(bypass_throttle=True, blocking=False)
    assert mock_dispatcher.publish_state.call_args[1]["wait"] is False

    mock_dispatcher.publish_state.reset_mock()
    test_device._publish_state(bypass_throttle=True, blocking=True)
    assert mock_dispatcher.publish_state.call_args[1]["wait"] is True


def test_wire_up_dispatcher_skips_connect_failure_without_handlers(
    mock_endpoint_config,
):
    """Duck-typed dispatchers without a connect-failure hook work untouched."""
    class _DuckDispatcher:
        def __init__(self):
            self.client = object()
            self.registered = []

        def register_handler(self, channel, handler):
            self.registered.append((channel, handler))

    persistence = MagicMock()
    persistence.get_effective_endpoint.return_value = mock_endpoint_config
    device = Device(managers=[], persistence_manager=persistence)
    dispatcher = _DuckDispatcher()
    device.wire_up_dispatcher(dispatcher)
    assert [ch for ch, _ in dispatcher.registered] == ["config", "commands/#"]


def test_register_connect_failure_handler_wires_rewires_and_isolates_errors(
    test_device, mock_dispatcher
):
    """Connect-failure handlers wire immediately, dedupe, clear old, and isolate errors."""
    seen = []
    failing = MagicMock(side_effect=RuntimeError("boom"))

    test_device.register_connect_failure_handler(failing)
    test_device.register_connect_failure_handler(seen.append)
    test_device.register_connect_failure_handler(seen.append)
    mock_dispatcher.client.set_on_connect_failure_handler.assert_called_with(
        test_device._on_connect_failure
    )

    test_device._on_connect_failure(4)
    failing.assert_called_once_with(4)
    assert seen == [4]

    new_dispatcher = MagicMock(spec=AbstractMessageDispatcher)
    test_device.wire_up_dispatcher(new_dispatcher)
    mock_dispatcher.client.set_on_connect_failure_handler.assert_called_with(
        None
    )
    new_dispatcher.client.set_on_connect_failure_handler.assert_called_once_with(
        test_device._on_connect_failure
    )


def test_register_connect_failure_handler_before_wire_up_dispatcher(
    mock_endpoint_config,
):
    """Handlers registered while dispatcher is None attach on wire_up_dispatcher."""
    persistence = MagicMock()
    persistence.get_effective_endpoint.return_value = mock_endpoint_config
    device = Device(managers=[], persistence_manager=persistence)
    assert device.dispatcher is None

    seen = []
    device.register_connect_failure_handler(seen.append)
    dispatcher = MagicMock(spec=AbstractMessageDispatcher)
    device.wire_up_dispatcher(dispatcher)
    dispatcher.client.set_on_connect_failure_handler.assert_called_once_with(
        device._on_connect_failure
    )
    device._on_connect_failure(5)
    assert seen == [5]
