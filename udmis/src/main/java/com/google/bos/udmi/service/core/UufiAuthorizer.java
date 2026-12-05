package com.google.bos.udmi.service.core;

import org.jetbrains.annotations.Nullable;
import udmi.schema.Envelope;
import udmi.schema.Envelope.SubType;
import udmi.schema.UufiControlBlock.Action;

/**
 * Modular authorization policy interface for inbound UUFI requests.
 *
 * <p>Policy decisions ("may this principal perform this operation on this resource?") are kept
 * behind this internal boundary so future principal-based grants (such as permitting selected
 * principals to publish {@code events/*}) require zero changes to the UUFI wire contract.
 */
public interface UufiAuthorizer {

  /**
   * Default policy allowing {@code config} data-plane writes and standard control actions while
   * denying inbound client writes to {@code events/*}, {@code model/*}, and {@code state/*}.
   */
  UufiAuthorizer DEFAULT = new DefaultUufiAuthorizer();

  /**
   * Assert that {@code principal} is authorized to execute the inbound UUFI operation described by
   * {@code envelope} and optional control {@code action} ({@code null} for data-plane writes).
   *
   * @throws AuthorizationException if the operation is not permitted
   */
  void authorize(String principal, Envelope envelope, @Nullable Action action);

  /**
   * Exception raised when an inbound UUFI request is denied by policy.
   */
  class AuthorizationException extends RuntimeException {

    public AuthorizationException(String message) {
      super(message);
    }
  }

  /**
   * Baseline policy denying non-config inbound writes until principal-based ACLs are configured.
   */
  final class DefaultUufiAuthorizer implements UufiAuthorizer {

    @Override
    public void authorize(String principal, Envelope envelope, @Nullable Action action) {
      if (action != null) {
        return;
      }
      SubType subType = envelope.subType;
      if (subType == SubType.EVENTS) {
        throw new AuthorizationException(
            "Principal '" + principal + "' is not authorized to publish UUFI events");
      }
      if (subType == SubType.MODEL) {
        throw new AuthorizationException(
            "UUFI model writes are not authorized; use registrar/reflector for model updates");
      }
      if (subType == SubType.STATE) {
        throw new AuthorizationException(
            "Principal '" + principal + "' is not authorized to write UUFI state");
      }
    }
  }
}
