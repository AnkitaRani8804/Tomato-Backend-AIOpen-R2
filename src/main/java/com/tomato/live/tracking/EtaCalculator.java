package com.tomato.live.tracking;

import com.tomato.live.orders.OrderDtos;
import com.tomato.live.orders.OrderStatus;
import com.tomato.live.riders.RiderLocationStore;

/**
 * Haversine ETA calculator at 20 km/h average urban delivery speed.
 * Before PICKED_UP: rider -> restaurant -> customer + 5 min buffer.
 * After PICKED_UP: rider -> customer.
 */
public final class EtaCalculator {

    private static final double EARTH_RADIUS_KM = 6371.0;
    private static final double AVG_SPEED_KMH = 20.0;
    private static final double PREP_HANDOFF_BUFFER_MINUTES = 5.0;

    private EtaCalculator() {}

    public static Integer estimateMinutes(OrderDtos.OrderResponse order, RiderLocationStore.RiderLocation riderLoc) {
        if (order == null || order.status().isTerminal() || riderLoc == null) {
            return null;
        }
        if (order.status() == OrderStatus.PICKED_UP) {
            double km = haversineKm(riderLoc.lat(), riderLoc.lng(), order.dropoff().lat(), order.dropoff().lng());
            return (int) Math.ceil((km / AVG_SPEED_KMH) * 60.0);
        }
        double toRestaurant = haversineKm(riderLoc.lat(), riderLoc.lng(), order.pickup().lat(), order.pickup().lng());
        double toCustomer = haversineKm(order.pickup().lat(), order.pickup().lng(), order.dropoff().lat(), order.dropoff().lng());
        return (int) Math.ceil(((toRestaurant + toCustomer) / AVG_SPEED_KMH) * 60.0 + PREP_HANDOFF_BUFFER_MINUTES);
    }

    public static double haversineKm(double lat1, double lng1, double lat2, double lng2) {
        double dLat = Math.toRadians(lat2 - lat1);
        double dLng = Math.toRadians(lng2 - lng1);
        double a = Math.sin(dLat / 2.0) * Math.sin(dLat / 2.0)
                + Math.cos(Math.toRadians(lat1)) * Math.cos(Math.toRadians(lat2))
                * Math.sin(dLng / 2.0) * Math.sin(dLng / 2.0);
        double c = 2.0 * Math.atan2(Math.sqrt(a), Math.sqrt(1.0 - a));
        return EARTH_RADIUS_KM * c;
    }
}
