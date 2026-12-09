package dev.nathan.sbaagentic.platform.internal.application;

import java.time.Instant;
import java.util.Map;

/** Signals contain only numeric observations, measurement boundaries, and fixed operator advice. */
public record DoctorHealth(Instant generatedAt, String status, Map<String, Check> checks) {
    public record Check(
            String status,
            Double value,
            double threshold,
            String unit,
            long samples,
            Instant measuredFrom,
            String detail) {
        static Check unknown(double limit, String unit, long samples, String detail) {

            return new Check("unknown", null, limit, unit, samples, null, detail);
        }

        static Check measured(
                double value, double limit, String unit, long samples, Instant from, String alert, String ok) {
            boolean exceeded = value > limit;

            return new Check(exceeded ? "alert" : "ok", value, limit, unit, samples, from, exceeded ? alert : ok);
        }
    }
}
