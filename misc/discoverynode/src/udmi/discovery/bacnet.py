
import ipaddress
import logging
import threading
import time
from typing import Any, Callable
import BAC0
from BAC0.core.devices.Device import DeviceDisconnected
import BAC0.core.io.IOExceptions
import udmi.discovery.discovery as discovery
import udmi.schema.discovery_event
from udmi.schema.discovery_event import DiscoveryEvent
from udmi.schema.discovery_event import DiscoveryPoint
import udmi.schema.state
import ipaddress
import enum
import concurrent.futures

BACNET_DEVICE_ID = 4194300
BACNET_MODEL_NAME = "DiscoveryNode"

# Simultaneous ip->bacnet resolve tasks in a targetted scan
RESOLVE_CONCURRENCY = 3

# Seconds without a new device after which a scan is considered complete
UNCHANGED_COUNT_THRESHOLD = 300

BAC0.log_level("silence")
for name in logging.getLogger().manager.loggerDict:
  if name.startswith("BAC0"):
    logging.getLogger(name).setLevel(logging.CRITICAL)

class BacnetObjectAcronyms(enum.StrEnum):
  """ Mapping of object names to accepted aronyms"""
  analogInput = "AI"
  analogOutput = "AO"
  analogValue = "AV"
  binaryInput = "BI"
  binaryOutput = "BO"
  binaryValue = "BV"
  loop = "LP"
  multiStateInput = "MSI"
  multiStateOutput = "MSO"
  multiStateValue = "MSV"
  characterstringValue = "CSV"

class CowardlyQuit(Exception):
  pass


def create_bacnet_stack(*, ip: str | None = None, port: int | None = None):
  """Creates the single BAC0 stack shared by every bacnet scan instance.

  BAC0 binds a UDP port, so exactly one stack must exist per process; the
  DiscoveryManager creates it once and passes it to each GlobalBacnetDiscovery.
  """
  return BAC0.lite(ip=ip, port=port, deviceId=BACNET_DEVICE_ID)


class GlobalBacnetDiscovery(discovery.DiscoveryController):
  """Bacnet discovery."""

  family = "bacnet"

  # Shares one BAC0 stack (and its discoveredDevices table) across instances,
  # so only one bacnet scan may run at any time. See DiscoveryController.exclusive.
  exclusive = True

  def __init__(
      self,
      state_entry: udmi.schema.state.Discovery,
      publisher: Callable[[DiscoveryEvent], None],
      *,
      scan_id: str,
      bacnet,
  ):
    """
    Args:
      state_entry: see DiscoveryController
      publisher: see DiscoveryController
      scan_id: see DiscoveryController
      bacnet: shared BAC0 stack from `create_bacnet_stack`
    """
    self.devices_published = set()
    self.targetted_devices_found = set()
    self.cancelled = None
    self.result_producer_thread = None
    self.resolver_dispatcher_thread = None
    self.bacnet = bacnet
    
    super().__init__(state_entry, publisher, scan_id=scan_id)

  def resolve_task_dispatcher(self, targets: list[ipaddress.IPv4Network]):
    """Dispatches ip->bacnet resolv tasks across simulateous workers

    Args:
      targets: networks whose host addresses are resolved. Hosts are expanded
        lazily, with a bounded number of tasks in flight, so that a large
        netblock is never held in memory or queued up front.
    """
    hosts_iter = (
        str(host)
        for target in targets
        for host in target.hosts()
    )
    max_in_flight = RESOLVE_CONCURRENCY * 2
    with concurrent.futures.ThreadPoolExecutor(max_workers=RESOLVE_CONCURRENCY) as executor:
      in_flight: set[concurrent.futures.Future] = set()
      exhausted = False
      while not exhausted or in_flight:
        if self.cancelled:
          executor.shutdown(True, cancel_futures=True)
          break
        while not exhausted and len(in_flight) < max_in_flight:
          if self.cancelled:
            break
          try:
            ip = next(hosts_iter)
          except StopIteration:
            exhausted = True
            break
          in_flight.add(executor.submit(self.resolve_task, ip))
        if not in_flight:
          break
        return_when = (
            concurrent.futures.ALL_COMPLETED
            if exhausted
            else concurrent.futures.FIRST_COMPLETED
        )
        _, in_flight = concurrent.futures.wait(
            in_flight, timeout=1, return_when=return_when
        )

  def parse_targets(self, addrs: list[str]) -> list[ipaddress.IPv4Network]:
    """Parses the targets of a targetted scan.

    Args:
      addrs: IPv4 addresses and netblocks, e.g. 192.168.1.5 or 192.168.1.0/24

    Returns:
      one network per target, a single address being a /32 network

    Raises:
      RuntimeError: if a target is not an IPv4 address or netblock
    """
    targets = []
    for addr in addrs:
      try:
        targets.append(ipaddress.IPv4Network(addr, strict=False))
      except ValueError as err:
        raise RuntimeError(
            f"bacnet scan target {addr} is not an IPv4 address or netblock"
        ) from err
    return targets

  def resolve_task(self, ip_address: str) -> None:
    if id := self.get_bacnet_id_from_ip(ip_address):
      self.log.debug("found bacnet %s at ip %s", id, ip_address)
      self.targetted_devices_found.add((ip_address, id))

  def get_bacnet_id_from_ip(self, ip_address: str) -> int | bool:
    try:
      _, addr = self.bacnet.read(f"{ip_address} device 4194303 objectIdentifier", None, 0, None, 3)
      return addr
    except BAC0.core.io.IOExceptions.NoResponseFromController:
      return False
    except Exception:
      return False

  def start_discovery(self):
    self.devices_published.clear()
    self.targetted_devices_found.clear()

    self.cancelled = False

    if not self.config.addrs:
      if self.bacnet.discoveredDevices:
        self.bacnet.discoveredDevices.clear()
      self.bacnet.discover(global_broadcast=True)
      device_list_function = self.discovery_device_list_producer
    else:
      # addrs could in thory be a device IP + address
      # or an MSTP address, but currently only IP addresses and netblocks
      # are supported.
      targets = self.parse_targets(self.config.addrs)

      self.resolver_dispatcher_thread = threading.Thread(
          target=self.resolve_task_dispatcher, args=[targets], daemon=True
      )
      self.resolver_dispatcher_thread.start()
      device_list_function = self.targetted_scan_device_list_producer

    self.result_producer_thread = threading.Thread(
        target=self.devices_consumer, args=[device_list_function], daemon=True
    )
    self.result_producer_thread.start()


  def stop_discovery(self):
    self.cancelled = True
    if self.resolver_dispatcher_thread and self.resolver_dispatcher_thread.is_alive():
      self.resolver_dispatcher_thread.join()
    if self.result_producer_thread and self.result_producer_thread.is_alive():
      self.result_producer_thread.join()


  def discover_device(self, device_address, device_id) -> DiscoveryEvent:
  
    ### Existence of a device
    ###################################################################
    event = udmi.schema.discovery_event.DiscoveryEvent(
        generation=self.generation,
        family=self.family,
        addr=str(device_id),
    )

    try:
      ipaddress.ip_address(device_address)
    except ValueError:
      pass
    else:
      event.families["ipv4"] = udmi.schema.discovery_event.DiscoveryFamily(
          addr=device_address
      ) 

    ### Basic Properties
    ###################################################################
    if self.config.depth in ["system", "refs"]:
      try:
        (
         object_name, 
         vendor_name, 
         firmware_version,
         model_name,
         serial_number, 
         description, 
         location, 
         application_version) = (
            self.bacnet.readMultiple(
                f"{device_address} device {device_id}"
                " objectName"
                " vendorName"
                " firmwareRevision"
                " modelName"
                " serialNumber" 
                " description"
                " location"
                " applicationSoftwareVersion"
            )
        )

        event.system.serial_no = serial_number
        event.system.hardware.make = vendor_name
        event.system.hardware.model = model_name

        event.system.ancillary["description"] = description
        event.system.ancillary["location"] = location
        event.system.ancillary["application_version"] = application_version
        event.system.ancillary["firmware"] = firmware_version
        event.system.ancillary["name"] = object_name

      except (BAC0.core.io.IOExceptions.SegmentationNotSupported, Exception) as err:
        self.log.exception(f"error reading from {device_address}/{device_id}")
        event.status = udmi.schema.discovery_event.Status("discovery.error", 500, str(err))
        return event

    ### Points
    ###################################################################
    if self.config.depth in ["refs"]:
      try:
        device = BAC0.device(device_address, device_id, self.bacnet, poll=0)
        # BAC0.device swallows APDU timeouts into DeviceDisconnected or an empty objects_list instead of raising.
        if isinstance(device, DeviceDisconnected) or not device.properties.objects_list:
          raise BAC0.core.io.IOExceptions.NoResponseFromController(
              f"Failed to connect or read objectList for {device_address}/{device_id}"
          )

        for point in device.points:
          ref = DiscoveryPoint()
          ref.name = point.properties.name
          ref.description = point.properties.description
          ref.ancillary["present_value"] = point.lastValue
          ref.type = point.properties.type
          if isinstance(point.properties.units_state, list): 
            ref.possible_values = point.properties.units_state
          elif isinstance(point.properties.units_state, str): 
            ref.units = point.properties.units_state
          point_id = BacnetObjectAcronyms[point.properties.type].value + ":" + point.properties.address
          event.refs[point_id] = ref
    
      except Exception as err:
        event.status = udmi.schema.discovery_event.Status("discovery.error", 500, str(err))
        self.log.exception(f"error reading from {device_address}/{device_id}")
        return event
    
    return event
  
  def targetted_scan_device_list_producer(self) -> set[tuple[str, str]]:
    """Returns the list of discovered devices from a targetted bacnet scan."""
    return self.targetted_devices_found
  
  def discovery_device_list_producer(self) -> set[tuple[str, str]]:
    """Returns the list of discovered devices from a global bacnet scan."""
    if self.bacnet.discoveredDevices is not None:
      return (
          set(self.bacnet.discoveredDevices.keys()) - self.devices_published
      )
    return set()


  @discovery.catch_exceptions_to_state
  @discovery.main_task
  def devices_consumer(self, producer = Callable[[], set[tuple[str, str]]]) -> None:
    # used to determine when a scan is complete
    # in reality to a who/is scan devices will respond very quickly (seconds)
    unchanged_device_count_seconds:int = 0

    try:
      while not self.cancelled:
        try:
          # Read before the devices, so that a device found by the last
          # resolve task is never missed.
          resolving = (
              self.resolver_dispatcher_thread is not None
              and self.resolver_dispatcher_thread.is_alive()
          )
          new_devices = (
              producer() - self.devices_published
          )
          
          if not new_devices:
            # A targetted scan can go a long time without finding a device
            # whilst it is still working through a netblock, so it is only
            # idle once every target has been resolved.
            if not resolving:
              unchanged_device_count_seconds += 1
            continue
          unchanged_device_count_seconds = 0

          for device in new_devices:
            # Check that it is not cancelled in the inner loop too because this
            # can take a long time to enumerate through all found devices.
            if self.cancelled:
              return
            
            address, id = device
            start = time.monotonic()
            event = self.discover_device(address, id)
            end = time.monotonic() 
            self.log.debug("discovery for %s completed in %s seconds", device, str(end - start))

            self.publish(event)
            self.devices_published.add(device)
        except AttributeError as err:
          self.log.exception(err)
        finally:
          if self.cancelled:
            return
          if unchanged_device_count_seconds > UNCHANGED_COUNT_THRESHOLD:
            return
          time.sleep(1)
    finally:
      if self.resolver_dispatcher_thread and self.resolver_dispatcher_thread.is_alive():
        self.cancelled = True
        self.resolver_dispatcher_thread.join()
