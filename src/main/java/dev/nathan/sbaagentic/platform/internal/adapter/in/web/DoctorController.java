package dev.nathan.sbaagentic.platform.internal.adapter.in.web;

import dev.nathan.sbaagentic.platform.internal.application.DoctorHealth;
import dev.nathan.sbaagentic.platform.internal.application.DoctorHealthService;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.RestController;

@RestController
public class DoctorController {
    private final DoctorHealthService doctor;

    public DoctorController(DoctorHealthService doctor) {
        this.doctor = doctor;
    }

    @GetMapping("/api/diagnostics/doctor")
    public DoctorHealth doctor() {

        return doctor.snapshot();
    }
}
