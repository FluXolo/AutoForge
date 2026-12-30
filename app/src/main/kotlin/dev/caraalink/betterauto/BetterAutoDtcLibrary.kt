package dev.caraalink.betterauto

/**
 * Plain-English OBD-II SAE J2012 diagnostic trouble code lookup (inspired by upstream
 * BetterAuto's `FaultCodes.kt`). Covers the most common Powertrain, Chassis, Body, and
 * Network fault codes with clean generic fallbacks by system prefix.
 */
object BetterAutoDtcLibrary {

    private val KNOWN_CODES = mapOf(
        "P0010" to "Camshaft position actuator circuit (Bank 1)",
        "P0011" to "Camshaft position timing over-advanced (Bank 1)",
        "P0012" to "Camshaft position timing over-retarded (Bank 1)",
        "P0016" to "Crankshaft / camshaft position correlation (Bank 1)",
        "P0030" to "Oxygen sensor heater control circuit (Bank 1 Sensor 1)",
        "P0087" to "Fuel rail / system pressure too low",
        "P0088" to "Fuel rail / system pressure too high",
        "P0100" to "Mass air flow (MAF) sensor circuit malfunction",
        "P0101" to "Mass air flow (MAF) sensor range / performance",
        "P0102" to "Mass air flow (MAF) sensor low input",
        "P0106" to "Manifold absolute pressure (MAP) sensor range / performance",
        "P0113" to "Intake air temperature sensor circuit high input",
        "P0115" to "Engine coolant temperature sensor circuit malfunction",
        "P0118" to "Engine coolant temperature sensor circuit high input",
        "P0121" to "Throttle position sensor range / performance",
        "P0128" to "Coolant thermostat below regulating temperature",
        "P0130" to "Oxygen sensor circuit malfunction (Bank 1 Sensor 1)",
        "P0131" to "Oxygen sensor low voltage (Bank 1 Sensor 1)",
        "P0133" to "Oxygen sensor slow response (Bank 1 Sensor 1)",
        "P0134" to "Oxygen sensor no activity detected (Bank 1 Sensor 1)",
        "P0135" to "Oxygen sensor heater circuit malfunction (Bank 1 Sensor 1)",
        "P0141" to "Oxygen sensor heater circuit malfunction (Bank 1 Sensor 2)",
        "P0171" to "System too lean (Bank 1) — check intake vacuum leak or MAF",
        "P0172" to "System too rich (Bank 1) — excess fuel or O2 sensor issue",
        "P0174" to "System too lean (Bank 2)",
        "P0175" to "System too rich (Bank 2)",
        "P0201" to "Cylinder 1 fuel injector circuit malfunction",
        "P0202" to "Cylinder 2 fuel injector circuit malfunction",
        "P0203" to "Cylinder 3 fuel injector circuit malfunction",
        "P0204" to "Cylinder 4 fuel injector circuit malfunction",
        "P0234" to "Turbocharger / supercharger overboost condition",
        "P0299" to "Turbocharger / supercharger underboost condition",
        "P0300" to "Random / multiple cylinder misfire detected",
        "P0301" to "Cylinder 1 misfire detected",
        "P0302" to "Cylinder 2 misfire detected",
        "P0303" to "Cylinder 3 misfire detected",
        "P0304" to "Cylinder 4 misfire detected",
        "P0305" to "Cylinder 5 misfire detected",
        "P0306" to "Cylinder 6 misfire detected",
        "P0325" to "Knock sensor 1 circuit malfunction",
        "P0335" to "Crankshaft position sensor circuit malfunction",
        "P0340" to "Camshaft position sensor circuit malfunction",
        "P0401" to "Exhaust gas recirculation (EGR) insufficient flow",
        "P0420" to "Catalyst system efficiency below threshold (Bank 1)",
        "P0430" to "Catalyst system efficiency below threshold (Bank 2)",
        "P0440" to "Evaporative emission (EVAP) control system malfunction",
        "P0442" to "EVAP system small leak detected — check fuel cap",
        "P0446" to "EVAP vent control circuit malfunction",
        "P0455" to "EVAP system gross leak detected — check fuel cap",
        "P0456" to "EVAP system very small leak detected",
        "P0500" to "Vehicle speed sensor malfunction",
        "P0505" to "Idle air control system malfunction",
        "P0507" to "Idle air control RPM higher than expected",
        "P0562" to "System battery / alternator voltage low",
        "P0563" to "System battery / alternator voltage high",
        "P0600" to "ECU serial communication link malfunction",
        "P0700" to "Transmission control system malfunction (MIL request)",
        "P0715" to "Transmission input / turbine speed sensor circuit",
        "P0720" to "Transmission output speed sensor circuit",
        "P0730" to "Incorrect gear ratio detected",
        "P0741" to "Torque converter clutch solenoid stuck off",
        "C0035" to "Left front wheel speed (ABS) sensor circuit",
        "C0040" to "Right front wheel speed (ABS) sensor circuit",
        "B0001" to "Driver frontal airbag deployment control circuit",
        "U0100" to "Lost communication with Engine Control Module (ECM/PCM)",
        "U0101" to "Lost communication with Transmission Control Module (TCM)",
        "U0121" to "Lost communication with Anti-Lock Brake System (ABS)",
        "U0140" to "Lost communication with Body Control Module (BCM)",
        "U0155" to "Lost communication with Instrument Panel Cluster (IPC)",
    )

    fun describe(rawCode: String): String {
        val code = rawCode.trim().uppercase()
        KNOWN_CODES[code]?.let { return it }
        if (code.length < 2) return "Diagnostic trouble code"
        return when (code[0]) {
            'P' -> when (code.getOrNull(2)) {
                '1', '2' -> "Powertrain: Fuel & air metering ($code)"
                '3' -> "Powertrain: Ignition / misfire system ($code)"
                '4' -> "Powertrain: Auxiliary emissions control ($code)"
                '5' -> "Powertrain: Vehicle speed & idle control ($code)"
                '6' -> "Powertrain: ECU & auxiliary outputs ($code)"
                '7', '8' -> "Powertrain: Transmission control ($code)"
                else -> "Powertrain diagnostic fault ($code)"
            }
            'C' -> "Chassis / ABS / suspension fault ($code)"
            'B' -> "Body / cabin / airbag electronics fault ($code)"
            'U' -> "CAN bus / module communication fault ($code)"
            else -> "Diagnostic trouble code ($code)"
        }
    }
}
