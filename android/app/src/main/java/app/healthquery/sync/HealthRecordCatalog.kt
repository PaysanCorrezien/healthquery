package app.healthquery.sync

import androidx.health.connect.client.permission.HealthPermission
import androidx.health.connect.client.HealthConnectClient
import androidx.health.connect.client.HealthConnectFeatures
import androidx.health.connect.client.records.*
import androidx.health.connect.client.records.Record
import java.util.Collections
import kotlin.reflect.KClass

/**
 * The complete record surface shipped by connect-client 1.1.0.  Keeping this list in one place
 * makes permission requests and changes-token scopes identical; records are serialized by
 * [HealthRecordSerializer] without reducing them to a lossy metric model.
 */
object HealthRecordCatalog {
    val recordTypes: List<KClass<out Record>> = listOf(
        ActiveCaloriesBurnedRecord::class,
        BasalBodyTemperatureRecord::class,
        BasalMetabolicRateRecord::class,
        BloodGlucoseRecord::class,
        BloodPressureRecord::class,
        BodyFatRecord::class,
        BodyTemperatureRecord::class,
        BodyWaterMassRecord::class,
        BoneMassRecord::class,
        CervicalMucusRecord::class,
        CyclingPedalingCadenceRecord::class,
        DistanceRecord::class,
        ElevationGainedRecord::class,
        ExerciseSessionRecord::class,
        FloorsClimbedRecord::class,
        HeartRateRecord::class,
        HeartRateVariabilityRmssdRecord::class,
        HeightRecord::class,
        HydrationRecord::class,
        IntermenstrualBleedingRecord::class,
        LeanBodyMassRecord::class,
        MenstruationFlowRecord::class,
        MenstruationPeriodRecord::class,
        MindfulnessSessionRecord::class,
        NutritionRecord::class,
        OvulationTestRecord::class,
        OxygenSaturationRecord::class,
        PlannedExerciseSessionRecord::class,
        PowerRecord::class,
        RespiratoryRateRecord::class,
        RestingHeartRateRecord::class,
        SexualActivityRecord::class,
        SkinTemperatureRecord::class,
        SleepSessionRecord::class,
        SpeedRecord::class,
        StepsCadenceRecord::class,
        StepsRecord::class,
        TotalCaloriesBurnedRecord::class,
        Vo2MaxRecord::class,
        WeightRecord::class,
        WheelchairPushesRecord::class,
    )

    val readPermissions: Set<String> = Collections.unmodifiableSet(
        (recordTypes.map(HealthPermission::getReadPermission) +
            HealthPermission.PERMISSION_READ_HEALTH_DATA_IN_BACKGROUND +
            HealthPermission.PERMISSION_READ_HEALTH_DATA_HISTORY).toSet()
    )

    private val featureGatedTypes: Map<KClass<out Record>, Int> = mapOf(
        PlannedExerciseSessionRecord::class to HealthConnectFeatures.FEATURE_PLANNED_EXERCISE,
        SkinTemperatureRecord::class to HealthConnectFeatures.FEATURE_SKIN_TEMPERATURE,
        MindfulnessSessionRecord::class to HealthConnectFeatures.FEATURE_MINDFULNESS_SESSION,
    )

    /** Permissions the installed Health Connect provider can actually grant on this device. */
    fun providerSupportedReadPermissions(client: HealthConnectClient): Set<String> {
        val unavailableFeatures = featureGatedTypes.values.filterTo(mutableSetOf()) { feature ->
            runCatching {
                client.features.getFeatureStatus(feature) != HealthConnectFeatures.FEATURE_STATUS_AVAILABLE
            }.getOrDefault(true)
        }
        return readPermissionsExcluding(unavailableFeatures)
    }

    internal fun readPermissionsExcluding(unavailableFeatures: Set<Int>): Set<String> {
        val supportedTypes = recordTypes.filter { type ->
            featureGatedTypes[type]?.let { it !in unavailableFeatures } ?: true
        }
        return (supportedTypes.map(HealthPermission::getReadPermission) +
            HealthPermission.PERMISSION_READ_HEALTH_DATA_IN_BACKGROUND +
            HealthPermission.PERMISSION_READ_HEALTH_DATA_HISTORY).toSet()
    }
}
