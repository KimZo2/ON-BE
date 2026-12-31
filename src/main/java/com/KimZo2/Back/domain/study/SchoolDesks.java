package com.KimZo2.Back.domain.study;

import java.util.LinkedHashMap;
import java.util.Map;

public final class SchoolDesks {
    public static final String LAYOUT_ID = "school-public-v1";
    public static final double WIDTH = 3120;
    public static final double HEIGHT = 992;
    public static final double SPAWN_X = 2200;
    public static final double SPAWN_Y = 536;
    public static final String SPAWN_DIRECTION = "down";
    public static final double ACCESS_RADIUS = 80;

    // ON-FE services/school/plan.js desks, in wire seat-ID order.
    private static final double[][] FEET = {
            {1843.52, 284}, {1944, 284}, {2044.48, 284}, {1843.52, 502}, {1944, 502},
            {2044.48, 502}, {1455, 409}, {1601, 409}, {1455, 531}, {1601, 531},
            {2355.52, 284}, {2456, 284}, {2556.48, 284}, {2355.52, 502}, {2456, 502},
            {2556.48, 502}, {2799, 409}, {2945, 409}, {2799, 531}, {2945, 531},
            {1843.52, 559}, {1944, 559}, {2044.48, 559}, {1843.52, 777}, {1944, 777},
            {2044.48, 777}, {1455, 684}, {1601, 684}, {1455, 806}, {1601, 806},
            {2355.52, 559}, {2456, 559}, {2556.48, 559}, {2355.52, 777}, {2456, 777},
            {2556.48, 777}, {2799, 684}, {2945, 684}, {2799, 806}, {2945, 806}
    };

    private static final RoomLayout LAYOUT = buildLayout();

    private SchoolDesks() {}

    private static RoomLayout buildLayout() {
        Map<Integer, RoomLayout.SeatPoint> seats = new LinkedHashMap<>();
        for (int i = 0; i < FEET.length; i++) {
            int seatId = i + 1;
            seats.put(seatId, new RoomLayout.SeatPoint(seatId, FEET[i][0], FEET[i][1], FEET[i][0], FEET[i][1]));
        }
        return new RoomLayout(LAYOUT_ID, FEET.length, WIDTH, HEIGHT, SPAWN_X, SPAWN_Y,
                SPAWN_DIRECTION, ACCESS_RADIUS, true, seats);
    }

    public static RoomLayout layout() {
        return LAYOUT;
    }

    static boolean near(int seat, double x, double y) {
        return LAYOUT.near(seat, x, y);
    }
}
