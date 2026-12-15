"""
Defines the abstract base class (ABC) for feature managers.

This module provides the core `BaseManager` interface that all
feature-specific managers (e.g., SystemManager, PointsetManager) must
implement to be orchestrated by the main Device class.
"""

import abc
import logging
import re
import threading
import time
from typing import Any
from typing import Callable
from typing import List
from typing import Optional
from typing import TYPE_CHECKING

from udmi.schema import Config
from udmi.schema import DataModel
from udmi.schema import Metadata
from udmi.schema import State

if TYPE_CHECKING:
    # To avoid circular import error
    from udmi.core.device import Device
    from udmi.core.messaging.abstract_dispatcher import \
        AbstractMessageDispatcher

LOGGER = logging.getLogger(__name__)
_SUBFOLDER_PATTERN = re.compile(r"^[a-z][a-z0-9_]*$")
_SUBSET_KEY_PATTERN = re.compile(r"^_?[a-z][a-z0-9]*(_[a-z0-9]+)*$")


class BaseManager(abc.ABC):
    """
    Abstract base class for all feature Managers.

    A manager implements a specific slice of UDMI logic (e.g., Pointset, Gateway).
    The Device class orchestrates multiple managers by routing config/commands
    to them and collecting state updates from them.
    """

    def __init__(self) -> None:
        self.model: Optional[Any] = None
        self._device: Optional["Device"] = None
        self._dispatcher: Optional["AbstractMessageDispatcher"] = None

        self._shutdown_event = threading.Event()
        self._active_threads: List[threading.Thread] = []

        LOGGER.debug("Initialized manager: %s", self.__class__.__name__)

    def set_device_context(self, device: "Device",
        dispatcher: "AbstractMessageDispatcher") -> None:
        """
        Provides the manager with a handle to the core device components.
        This is called by the Device during initialization.
        """
        self._device = device
        self._dispatcher = dispatcher

    @property
    @abc.abstractmethod
    def model_field_name(self) -> str:
        """
        The field from the Metadata object this manager corresponds to.
        Returns None if the manager does not use metadata.
        """

    @property
    def is_connected(self) -> bool:
        """Checks if the underlying dispatcher and client are connected."""
        return self._dispatcher is not None and self._dispatcher.is_connected()

    @property
    def is_ready(self) -> bool:
        """Checks if the device is connected and ready."""
        return self._device is not None and self._device.is_ready

    def set_model(self, model: Metadata) -> None:
        """
        Extracts the manager-specific metadata from the global Metadata object.
        """
        field = self.model_field_name
        if field:
            self.model = getattr(model, field, None)

    def publish_event(self, event_model: DataModel, subfolder: str,
        device_id: Optional[str] = None) -> None:
        """
        Helper method for managers to publish events.

        Args:
            event_model: The UDMI data model to publish.
            subfolder: The event subfolder (e.g., 'system', 'pointset').
            device_id: (Optional) The device ID to publish for.
        """
        if not self._dispatcher:
            LOGGER.error("Manager %s cannot publish event: dispatcher not set.",
                         self.__class__.__name__)
            return

        self._dispatcher.publish_event(f"events/{subfolder}", event_model,
                                       device_id)

    def publish_upload(  # pylint: disable=too-many-arguments
        self,
        upload_model: DataModel,
        subfolder: str,
        subset_key: str,
        device_id: Optional[str] = None,
        *,
        wait: bool = False,
        timeout: Optional[float] = 10.0,
    ) -> None:
        """
        Helper method for managers to publish chunked upload messages.

        Args:
            upload_model: The UDMI upload data model to publish.
            subfolder: The upload subfolder (e.g., 'discovery'), matching
                ``^[a-z][a-z0-9_]*$``.
            subset_key: The stream discriminator mapped to Envelope.subSetKey
                (must match ``^_?[a-z][a-z0-9]*(_[a-z0-9]+)*$``).
            device_id: (Optional) The device ID to publish for.
            wait: (Optional) If True, blocks until QoS 1 acknowledgement.
            timeout: (Optional) Maximum seconds to wait when ``wait=True``.

        Raises:
            ValueError: If ``subfolder`` or ``subset_key`` is missing or
                malformed.
            RuntimeError: If the dispatcher is not set or publishing fails.
        """
        if not isinstance(subfolder, str) or not _SUBFOLDER_PATTERN.fullmatch(
            subfolder
        ):
            raise ValueError(
                f"Invalid upload subfolder {subfolder!r}: must match"
                f" {_SUBFOLDER_PATTERN.pattern}"
            )
        if not isinstance(subset_key, str) or not _SUBSET_KEY_PATTERN.fullmatch(
            subset_key
        ):
            raise ValueError(
                f"Invalid upload subset_key {subset_key!r}: must match"
                f" {_SUBSET_KEY_PATTERN.pattern}"
            )
        if not self._dispatcher:
            raise RuntimeError(
                f"Manager {self.__class__.__name__} cannot publish upload:"
                " dispatcher not set."
            )

        topic = f"uploads/{subfolder}/{subset_key}"
        self._dispatcher.publish_upload(
            topic, upload_model, device_id, wait=wait, timeout=timeout
        )

    def trigger_state_update(self, immediate: bool = False) -> None:
        """
        Requests the device to publish its state.

        Args:
            immediate: If True, blocks until the state is handed to the transport.
        """
        if self._device:
            self._device.trigger_state_update(immediate=immediate)
        else:
            LOGGER.warning(
                "Manager %s cannot trigger update: Device context not set.",
                self.__class__.__name__)

    def start(self) -> None:
        """
        Called by the Device when the main loop starts.
        Optional to implement; for managers that need an init process.
        """

    def stop(self) -> None:
        """
        Called by the Device when the main loop stops.
        Signals all periodic tasks to exit and joins threads.
        """
        LOGGER.info("Stopping manager: %s", self.__class__.__name__)
        self._shutdown_event.set()

        for thread in self._active_threads:
            if thread.is_alive():
                thread.join(timeout=1.0)
        self._active_threads.clear()

    def start_periodic_task(self,
        interval_getter: Callable[[], float],
        task: Callable[[], None],
        name: str = "periodic_task") -> threading.Event:
        """
        Starts a background thread that executes 'task' periodically.

        Args:
            interval_getter: Function returning current interval in seconds.
            task: The function to execute.
            name: Name of the thread for debugging.

        Returns:
            threading.Event: An event to wake up the loop immediately.
        """
        wake_event = threading.Event()

        def _loop() -> None:
            LOGGER.info("Starting periodic task: %s", name)
            while not self._shutdown_event.is_set():
                start_time = time.time()

                try:
                    task()
                except Exception as e: # pylint: disable=broad-exception-caught
                    LOGGER.error("Error in task '%s': %s", name, e,
                                 exc_info=True)

                elapsed = time.time() - start_time
                current_interval = interval_getter()
                sleep_time = max(0.1, current_interval - elapsed)

                if self._shutdown_event.is_set():
                    break

                woken = wake_event.wait(timeout=sleep_time)

                if woken:
                    LOGGER.debug("Task '%s' woken up early via event.", name)
                    wake_event.clear()

        thread = threading.Thread(target=_loop, name=name, daemon=True)
        self._active_threads.append(thread)
        thread.start()

        return wake_event

    @abc.abstractmethod
    def handle_config(self, config: Config) -> None:
        """
        Handle a newly received config message.
        """
        raise NotImplementedError

    @abc.abstractmethod
    def handle_command(self, command_name: str, payload: dict) -> None:
        """
        Handle a newly received command.
        """
        raise NotImplementedError

    @abc.abstractmethod
    def update_state(self, state: State) -> None:
        """
        Contribute to the state object before it is published.
        """
        raise NotImplementedError
