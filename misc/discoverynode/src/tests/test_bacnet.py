# pylint: disable=protected-access

"""Test the targetted bacnet discovery scan"""
import datetime
import time
from typing import Callable
from unittest import mock
import BAC0.core.io.IOExceptions
import pytest
import udmi.discovery.bacnet
import udmi.schema.state
import udmi.schema.util
from udmi.schema.config import DiscoveryFamily


def until_true(func: Callable, message: str, timeout: int):
  """Blocks until given func returns True

  Args:
    func: Predicate function
    message: Message
    timeout: Seconds to wait

  Raises:
    Exception if timeout has elapsed
  """
  expiry_time = time.monotonic() + timeout
  while time.monotonic() < expiry_time:
    if func():
      return True
    time.sleep(0.1)
  raise Exception(f"Timed out waiting {timeout}s for {message}")


def make_timestamp(*, seconds_from_now=0):
  return udmi.schema.util.datetime_serializer(
      udmi.schema.util.current_time_utc()
      + datetime.timedelta(seconds=seconds_from_now)
  )


def make_bacnet_stack(devices: dict[str, int], delay: float = 0):
  """Returns a mocked BAC0 stack which answers reads for the given devices.

  Args:
    devices: ip address -> bacnet device id of the devices which respond
    delay: seconds each read takes
  """

  def read(request, *_args):
    time.sleep(delay)
    target_ip = request.split(" ")[0]
    if target_ip in devices:
      return ("device", devices[target_ip])
    raise BAC0.core.io.IOExceptions.NoResponseFromController()

  stack = mock.MagicMock()
  stack.read.side_effect = read
  return stack


def read_requests(stack) -> list[str]:
  """Returns the raw read requests sent to the mocked BAC0 stack."""
  return [call.args[0] for call in stack.read.call_args_list]


def make_controller(stack, publisher=None):
  return udmi.discovery.bacnet.GlobalBacnetDiscovery(
      udmi.schema.state.Discovery(),
      publisher or mock.MagicMock(),
      scan_id="families/bacnet",
      bacnet=stack,
  )


def published_devices(publisher) -> dict[str, str]:
  """Returns {bacnet device id: ipv4 address} of published device events."""
  return {
      call.args[0].addr: call.args[0].families["ipv4"].addr
      for call in publisher.call_args_list
      if call.args[0].addr
  }


def test_targetted_netblock_expansion():
  stack = make_bacnet_stack({})
  bacnet = make_controller(stack)

  bacnet.apply_config(DiscoveryFamily(
      generation=make_timestamp(),
      addrs=["192.168.1.0/30", "10.0.0.1"],
  ))
  until_true(
      lambda: bacnet.resolver_dispatcher_thread
      and not bacnet.resolver_dispatcher_thread.is_alive(),
      "targets to be resolved",
      5,
  )

  assert sorted(read_requests(stack)) == [
      "10.0.0.1 device 4194303 objectIdentifier",
      "192.168.1.1 device 4194303 objectIdentifier",
      "192.168.1.2 device 4194303 objectIdentifier",
  ]


def test_targetted_netblock_publishes_found_devices():
  stack = make_bacnet_stack({"192.168.1.2": 1234, "10.0.0.1": 5678})
  publisher = mock.MagicMock()
  bacnet = make_controller(stack, publisher)

  bacnet.apply_config(DiscoveryFamily(
      generation=make_timestamp(),
      addrs=["192.168.1.0/30", "10.0.0.1"],
  ))
  until_true(
      lambda: len(published_devices(publisher)) == 2,
      "found devices to be published",
      5,
  )

  assert published_devices(publisher) == {
      "1234": "192.168.1.2",
      "5678": "10.0.0.1",
  }


@pytest.mark.parametrize(
    "target",
    ["not-an-ip", "192.168.1.999", "192.168.1.0/33", "192.168.1.1:47808", "fe80::/64"],
)
def test_targetted_invalid_target_fails_scan(target):
  stack = make_bacnet_stack({})
  bacnet = make_controller(stack)

  bacnet.apply_config(DiscoveryFamily(
      generation=make_timestamp(),
      addrs=["192.168.1.0/30", target],
  ))
  until_true(
      lambda: bacnet.state.status is not None,
      "scan to report an error",
      5,
  )

  assert bacnet.state.status.category == "discovery.error"
  assert target in bacnet.state.status.message
  assert bacnet.state.phase == udmi.schema.state.Phase.stopped
  assert read_requests(stack) == []


def test_targetted_netblock_early_cancel():
  stack = make_bacnet_stack({}, delay=1)
  bacnet = make_controller(stack)

  bacnet.apply_config(DiscoveryFamily(
      generation=make_timestamp(),
      addrs=["192.168.1.0/25"],
  ))
  until_true(
      lambda: stack.read.call_count >= 1,
      "resolve task to start",
      5,
  )

  bacnet._stop()

  until_true(
      lambda: bacnet.state.phase == udmi.schema.state.Phase.stopped,
      "discovery to stop",
      5,
  )
  assert not bacnet.resolver_dispatcher_thread.is_alive()
  assert 1 < stack.read.call_count < 50


def test_targetted_scan_not_ended_while_netblock_is_resolving():
  # The only device is the last host of the netblock, and is reached long after
  # the scan has gone without a new device for longer than the idle threshold.
  stack = make_bacnet_stack({"192.168.1.14": 1234}, delay=0.5)
  publisher = mock.MagicMock()
  bacnet = make_controller(stack, publisher)

  with mock.patch.object(udmi.discovery.bacnet, "UNCHANGED_COUNT_THRESHOLD", 1):
    bacnet.apply_config(DiscoveryFamily(
        generation=make_timestamp(),
        addrs=["192.168.1.0/28"],
    ))
    until_true(
        lambda: bacnet.state.phase == udmi.schema.state.Phase.stopped,
        "discovery to finish",
        20,
    )

  assert len(read_requests(stack)) == 14
  assert published_devices(publisher) == {"1234": "192.168.1.14"}
