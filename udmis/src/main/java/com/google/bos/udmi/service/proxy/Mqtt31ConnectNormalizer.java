package com.google.bos.udmi.service.proxy;

import io.netty.buffer.ByteBuf;
import io.netty.channel.ChannelHandlerContext;
import io.netty.handler.codec.ByteToMessageDecoder;
import java.util.List;

/**
 * Normalizes legacy MQTT 3.1 ({@code MQIsdp}, level 3) {@code CONNECT} frames to MQTT 3.1.1
 * ({@code MQTT}, level 4) prior to Netty 4.1.63's {@code MqttDecoder}, which otherwise rejects
 * MQTT 3.1 client identifiers longer than 23 characters.
 *
 * <p>Removes itself from the pipeline immediately after inspecting the first packet.
 */
final class Mqtt31ConnectNormalizer extends ByteToMessageDecoder {

  private static final int CONNECT_FIXED_HEADER = 0x10;
  private static final byte[] MQTT_31_HEADER = {
      0x00, 0x06, 'M', 'Q', 'I', 's', 'd', 'p', 0x03
  };
  private static final byte[] MQTT_311_HEADER = {
      0x00, 0x04, 'M', 'Q', 'T', 'T', 0x04
  };
  private static final int MAX_REMAINING_LENGTH_BYTES = 4;

  @Override
  protected void decode(ChannelHandlerContext ctx, ByteBuf in, List<Object> out) {
    if (!in.isReadable()) {
      return;
    }

    int startIdx = in.readerIndex();
    int firstByte = in.getUnsignedByte(startIdx);
    if ((firstByte & 0xF0) != CONNECT_FIXED_HEADER) {
      passThroughAndRemove(ctx, in, out);
      return;
    }

    int idx = startIdx + 1;
    int multiplier = 1;
    int remainingLength = 0;
    int lengthBytes = 0;
    while (true) {
      if (idx >= in.writerIndex()) {
        return; // Wait for remaining length bytes.
      }
      int digit = in.getUnsignedByte(idx++);
      remainingLength += (digit & 0x7F) * multiplier;
      lengthBytes++;
      if ((digit & 0x80) == 0) {
        break;
      }
      if (lengthBytes >= MAX_REMAINING_LENGTH_BYTES) {
        passThroughAndRemove(ctx, in, out);
        return;
      }
      multiplier *= 128;
    }

    if (remainingLength < MQTT_31_HEADER.length) {
      passThroughAndRemove(ctx, in, out);
      return;
    }

    int protocolStart = idx;
    if (in.writerIndex() - protocolStart < MQTT_31_HEADER.length) {
      return; // Wait for protocol name and level bytes.
    }

    if (!matchesMqtt31Header(in, protocolStart)) {
      passThroughAndRemove(ctx, in, out);
      return;
    }

    // Rewrite fixed header + adjusted remaining length + MQTT 3.1.1 protocol header,
    // leaving the remaining CONNECT flags, keep-alive, and payload bytes intact.
    int newRemainingLength = remainingLength - (MQTT_31_HEADER.length - MQTT_311_HEADER.length);
    ByteBuf rewritten = ctx.alloc().buffer(1 + MAX_REMAINING_LENGTH_BYTES + MQTT_311_HEADER.length);
    rewritten.writeByte(firstByte);
    writeRemainingLength(rewritten, newRemainingLength);
    rewritten.writeBytes(MQTT_311_HEADER);

    in.readerIndex(protocolStart + MQTT_31_HEADER.length);
    out.add(rewritten);
    if (in.isReadable()) {
      out.add(in.readRetainedSlice(in.readableBytes()));
    }
    ctx.pipeline().remove(this);
  }

  private void passThroughAndRemove(ChannelHandlerContext ctx, ByteBuf in, List<Object> out) {
    out.add(in.readRetainedSlice(in.readableBytes()));
    ctx.pipeline().remove(this);
  }

  private static boolean matchesMqtt31Header(ByteBuf buf, int offset) {
    for (int i = 0; i < MQTT_31_HEADER.length; i++) {
      if (buf.getByte(offset + i) != MQTT_31_HEADER[i]) {
        return false;
      }
    }
    return true;
  }

  private static void writeRemainingLength(ByteBuf out, int value) {
    int remaining = value;
    do {
      int digit = remaining % 128;
      remaining /= 128;
      if (remaining > 0) {
        digit |= 0x80;
      }
      out.writeByte(digit);
    } while (remaining > 0);
  }
}
