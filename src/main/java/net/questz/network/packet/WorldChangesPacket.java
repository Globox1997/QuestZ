package net.questz.network.packet;

import net.minecraft.network.PacketByteBuf;
import net.minecraft.network.codec.PacketCodec;
import net.minecraft.network.codec.PacketCodecs;
import net.minecraft.network.packet.CustomPayload;
import net.questz.QuestzMain;

import java.util.HashMap;
import java.util.Map;

public record WorldChangesPacket(Map<String, Boolean> changes) implements CustomPayload {

    public static final CustomPayload.Id<WorldChangesPacket> PACKET_ID = new CustomPayload.Id<>(QuestzMain.identifierOf("world_changes_packet"));

    public static final PacketCodec<PacketByteBuf, WorldChangesPacket> PACKET_CODEC = PacketCodec.tuple(
            PacketCodecs.map(HashMap::new, PacketCodecs.STRING, PacketCodecs.BOOL), WorldChangesPacket::changes, WorldChangesPacket::new);

    @Override
    public Id<? extends CustomPayload> getId() {
        return PACKET_ID;
    }
}
