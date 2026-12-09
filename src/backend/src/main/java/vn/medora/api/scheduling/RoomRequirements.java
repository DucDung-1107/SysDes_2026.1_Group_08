package vn.medora.api.scheduling;

import java.util.*;

/** Booking and procedure allocation must apply the same room policy. */
public final class RoomRequirements {
    private RoomRequirements() { }

    public static boolean matches(Map<String, Object> room, Map<String, Object> service) {
        String roomType = Objects.toString(service.get("requiredRoomType"), "").strip();
        return (roomType.isEmpty() || roomType.equalsIgnoreCase(Objects.toString(room.get("roomType"), "").strip()))
            && equipment(room.get("equipment")).containsAll(equipment(service.get("requiredEquipment")));
    }

    public static Set<String> equipment(Object value) {
        Set<String> result = new HashSet<>();
        for (String item : Objects.toString(value, "").split("[,\\r\\n]+")) {
            if (!item.isBlank()) { result.add(item.strip().toUpperCase(Locale.ROOT)); }
        }
        return result;
    }
}
