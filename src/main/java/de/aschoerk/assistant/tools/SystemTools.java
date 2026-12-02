package de.aschoerk.assistant.tools;

import org.springframework.ai.tool.annotation.Tool;
import org.springframework.stereotype.Component;
import oshi.SystemInfo;
import oshi.hardware.CentralProcessor;
import oshi.hardware.GlobalMemory;
import oshi.software.os.OperatingSystem;

import java.util.LinkedHashMap;
import java.util.Map;

@Component
public class SystemTools {

    private final SystemInfo si = new SystemInfo();

    @Tool(description = "Get detailed information about the local system: OS, CPU, memory, uptime, load. Useful for questions about the machine this assistant is running on.")
    public String getSystemInfo() {
        OperatingSystem os = si.getOperatingSystem();
        CentralProcessor cpu = si.getHardware().getProcessor();
        GlobalMemory mem = si.getHardware().getMemory();

        Map<String, Object> info = new LinkedHashMap<>();
        info.put("os", os.toString());
        info.put("uptimeSeconds", os.getSystemUptime());
        info.put("cpuModel", cpu.getProcessorIdentifier().getName());
        info.put("logicalCores", cpu.getLogicalProcessorCount());
        info.put("physicalCores", cpu.getPhysicalProcessorCount());
        info.put("totalMemoryGB", String.format("%.2f", mem.getTotal() / 1e9));
        info.put("availableMemoryGB", String.format("%.2f", mem.getAvailable() / 1e9));
        info.put("loadAverage", os.getSystemLoadAverage(1));

        return info.toString();
    }
}
