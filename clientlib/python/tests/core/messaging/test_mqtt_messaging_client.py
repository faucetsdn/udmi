"""
Unit tests for the `MqttMessagingClient` class.

This module tests the `MqttMessagingClient` in isolation by mocking the
underlying `paho.mqtt.client` library.
"""

from unittest.mock import MagicMock
from unittest.mock import call

import pytest

from udmi.core.auth import AuthProvider
from udmi.core.messaging.abstract_client import AbstractMessagingClient
from udmi.core.messaging.mqtt_messaging_client import MqttClientCallbacks
from udmi.core.messaging.mqtt_messaging_client import MqttMessagingClient
from udmi.core.messaging.mqtt_messaging_client import TlsConfig
from udmi.schema import EndpointConfiguration


# pylint: disable=redefined-outer-name,protected-access,unused-argument
# pylint: disable=comparison-with-callable,too-many-arguments,too-many-positional-arguments


@pytest.fixture
def mock_auth_provider():
    """Provides a mock AuthProvider."""
    provider = MagicMock(spec=AuthProvider)
    provider.get_username.return_value = "mock_user"
    provider.get_password.return_value = "mock_pass"
    return provider


@pytest.fixture
def base_endpoint_config():
    """A base EndpointConfiguration for a device."""
    return EndpointConfiguration(
        client_id="projects/p/l/r/d",
        hostname="mock.host",
        port=8883,
        topic_prefix="/devices/"
    )


@pytest.fixture
def mqtt_client(mock_paho_client_class, base_endpoint_config,
    mock_auth_provider):
    """
    Returns an instance of MqttMessagingClient with paho mocked.
    Relies on mock_paho_client_class from conftest.py.
    """
    client = MqttMessagingClient(
        endpoint_config=base_endpoint_config,
        auth_provider=mock_auth_provider
    )
    return client


def test_init_configures_paho(mock_paho_client_class,
    mock_paho_client_instance,
    base_endpoint_config):
    """
    Test init configures paho
    Verify paho.mqtt.client.Client was called with the correct client_id.
    Verify the instance's on_connect, on_message, and on_disconnect
    properties were set.
    """
    client = MqttMessagingClient(
        endpoint_config=base_endpoint_config,
        auth_provider=None
    )

    mock_paho_client_class.assert_called_with(
        client_id=base_endpoint_config.client_id
    )

    assert mock_paho_client_instance.on_connect == client._on_connect
    assert mock_paho_client_instance.on_message == client._on_message
    assert mock_paho_client_instance.on_disconnect == client._on_disconnect


@pytest.mark.parametrize("port, cert_file, enable_tls, should_be_called", [
    (8883, None, None, True),  # Test 1: Secure port
    (1883, "path", None, True),  # Test 2: Insecure port, but cert provided
    (1883, None, False, False),  # Test 3: Insecure port, explicitly disabled
    (1883, None, None, False),
    # Test 4: Insecure port, no certs, implicit disable
    (8883, None, False, False)  # Test 5: Secure port, explicitly disabled
])
def test_tls_inference_logic(port, cert_file, enable_tls, should_be_called,
    mock_paho_client_instance, base_endpoint_config):
    """
    Tests all combinations of port, certs, and enable_tls flag.
    """
    config = base_endpoint_config
    config.port = port
    tls_config = TlsConfig(cert_file=cert_file, enable_tls=enable_tls)

    client = MqttMessagingClient(
        endpoint_config=config,
        tls_config=tls_config
    )

    try:
        client.connect()
    except FileNotFoundError:
        pass

    if should_be_called:
        mock_paho_client_instance.tls_set.assert_called_once()
    else:
        mock_paho_client_instance.tls_set.assert_not_called()


def test_auth_configuration_priority(mock_paho_client_instance,
    base_endpoint_config, mock_auth_provider):
    """
    test_auth_configuration_priority
    Test 1 (Pure mTLS): cert_file/key_file present, auth_provider is None.
    Test 2 (Provider): Only provider is present.
    """
    # Test 1: Pure mTLS (No Auth Provider)
    client_mtls = MqttMessagingClient(
        endpoint_config=base_endpoint_config,
        auth_provider=None,  # Pass None to ensure pure mTLS behavior
        tls_config=TlsConfig(cert_file="client.crt",  # mTLS certs
                             key_file="client.key")
    )

    try:
        client_mtls.connect()
    except FileNotFoundError:
        pass

    mock_paho_client_instance.tls_set.assert_called_once()
    mock_paho_client_instance.username_pw_set.assert_not_called()

    mock_paho_client_instance.reset_mock()

    # --- Test 2: Provider ---
    client_auth = MqttMessagingClient(
        endpoint_config=base_endpoint_config,
        auth_provider=mock_auth_provider,
        tls_config=TlsConfig(cert_file=None, key_file=None)
    )

    client_auth.connect()

    mock_paho_client_instance.tls_set.assert_called_once()
    mock_paho_client_instance.username_pw_set.assert_called_once_with(
        username="mock_user",
        password="mock_pass"
    )


def test_publish_topic_formatting(mqtt_client, mock_paho_client_instance):
    """
    test_publish_topic_formatting
    Verify mock_paho_client_instance.publish was called with the
            full topic.
    """
    mqtt_client.publish("state", "{\"message\": \"hi\"}")

    mock_paho_client_instance.publish.assert_called_once_with(
        "/devices/d/state",
        "{\"message\": \"hi\"}",
        qos=1
    )


def test_on_message_topic_parsing(mqtt_client):
    """
    test_on_message_topic_parsing
    Verify that mock callback was called with the simple channel.
    """
    mock_callback = MagicMock()
    mqtt_client.set_on_message_handler(mock_callback)

    mock_msg = MagicMock()
    mock_msg.topic = "/devices/d/commands/reboot"
    mock_msg.payload = b'{"delay": 10}'

    mqtt_client._on_message(None, None, mock_msg)

    mock_callback.assert_called_once_with(
        "d",
        "commands/reboot",
        '{"delay": 10}'
    )


def test_on_connect_subscribes_to_channels(mqtt_client,
    mock_paho_client_instance):
    """
    test_on_connect_subscribes_to_channels
    Verify mock_paho_client_instance.subscribe was called with
    the full topic.
    """
    mqtt_client.register_channel_subscription("config")
    mqtt_client.register_channel_subscription("commands/#")

    mqtt_client._on_connect(mock_paho_client_instance, None, None, 0)

    expected_calls = [
        call("/devices/d/config", qos=1),
        call("/devices/d/commands/#", qos=1)
    ]
    mock_paho_client_instance.subscribe.assert_has_calls(
        expected_calls,
        any_order=True
    )


def test_on_disconnect_calls_callback(mqtt_client):
    """
    Verify that the registered on_disconnect handler is called.
    """
    mock_disconnect_handler = MagicMock()
    mqtt_client.set_on_disconnect_handler(mock_disconnect_handler)

    mqtt_client._on_disconnect(None, None, None, 5)

    mock_disconnect_handler.assert_called_once_with(5)


def test_abstract_client_default_connect_failure_handler_is_noop():
    """Subclasses omitting set_on_connect_failure_handler still instantiate."""
    class _MinimalClient(AbstractMessagingClient):
        def connect(self):
            pass

        def publish(self, channel, payload, device_id=None, wait=False, *,
                    raise_on_error=False, timeout=None):
            pass

        def register_channel_subscription(self, channel, device_id=None):
            pass

        def run(self):
            pass

        def close(self):
            pass

        def check_authentication(self):
            pass

        def set_on_message_handler(self, handler):
            pass

        def set_on_connect_handler(self, handler):
            pass

        def set_on_disconnect_handler(self, handler):
            pass

        def is_connected(self):
            return False

    client = _MinimalClient()
    handler = MagicMock()
    assert client.set_on_connect_failure_handler(handler) is None
    assert client.set_on_connect_failure_handler(None) is None
    handler.assert_not_called()


def test_mqtt_client_callbacks_backwards_compatible_construction():
    """Default and 3-arg positional MqttClientCallbacks construction work."""
    empty = MqttClientCallbacks()
    assert empty.on_message is None
    assert empty.on_connect is None
    assert empty.on_disconnect is None
    assert empty.on_connect_failure is None

    on_msg, on_conn, on_disc, on_fail = MagicMock(), MagicMock(), MagicMock(), MagicMock()
    positional = MqttClientCallbacks(on_msg, on_conn, on_disc)
    assert positional.on_message is on_msg
    assert positional.on_connect is on_conn
    assert positional.on_disconnect is on_disc
    assert positional.on_connect_failure is None

    with_failure = MqttClientCallbacks(on_connect_failure=on_fail)
    assert with_failure.on_connect_failure is on_fail


def test_on_connect_failure_callback_invoked_and_normalizes_reason_code(
    mqtt_client, mock_paho_client_instance
):
    """Non-zero _on_connect invokes handler with int code; zero and unset do not."""
    from paho.mqtt.packettypes import PacketTypes  # pylint: disable=import-outside-toplevel
    from paho.mqtt.reasoncodes import ReasonCode  # pylint: disable=import-outside-toplevel

    # No handler registered: must not raise.
    mqtt_client._on_connect(mock_paho_client_instance, None, None, 4)

    handler = MagicMock()
    mqtt_client.set_on_connect_failure_handler(handler)

    mqtt_client._on_connect(mock_paho_client_instance, None, None, 0)
    mqtt_client._on_connect(
        mock_paho_client_instance, None, None,
        ReasonCode(PacketTypes.CONNACK, identifier=0),
    )
    handler.assert_not_called()

    mqtt_client._on_connect(mock_paho_client_instance, None, None, 4)
    mqtt_client._on_connect(
        mock_paho_client_instance, None, None,
        ReasonCode(PacketTypes.CONNACK, identifier=134),
    )
    assert handler.call_args_list == [call(4), call(134)]
    assert all(type(c.args[0]) is int for c in handler.call_args_list)

    handler.reset_mock()
    mqtt_client.set_on_connect_failure_handler(None)
    mqtt_client._on_connect(mock_paho_client_instance, None, None, 5)
    handler.assert_not_called()
