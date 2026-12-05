package com.example.data

import androidx.room.Dao
import androidx.room.Insert
import androidx.room.OnConflictStrategy
import androidx.room.Query
import androidx.room.Update
import kotlinx.coroutines.flow.Flow

@Dao
interface GColorLabDao {

    // --- Source Sensor DNA ---
    @Query("SELECT * FROM source_sensor_dna ORDER BY isActiveDefault DESC, sampleCount DESC, updatedAt DESC")
    fun observeAllSourceProfiles(): Flow<List<SourceSensorDnaEntity>>

    @Query("SELECT * FROM source_sensor_dna ORDER BY isActiveDefault DESC, sampleCount DESC, updatedAt DESC")
    suspend fun getAllSourceProfilesOnce(): List<SourceSensorDnaEntity>

    @Query("SELECT * FROM source_sensor_dna WHERE exifSignatureKey = :signatureKey LIMIT 1")
    suspend fun findSourceBySignature(signatureKey: String): SourceSensorDnaEntity?

    @Query("SELECT * FROM source_sensor_dna WHERE pipelineType = 'INTERNAL_LOCKED_CAMERA' LIMIT 1")
    suspend fun findInternalCameraProfile(): SourceSensorDnaEntity?

    @Insert(onConflict = OnConflictStrategy.REPLACE)
    suspend fun upsertSourceProfile(profile: SourceSensorDnaEntity): Long

    @Update
    suspend fun updateSourceProfile(profile: SourceSensorDnaEntity)

    @Query("UPDATE source_sensor_dna SET isActiveDefault = CASE WHEN id = :activeId THEN 1 ELSE 0 END")
    suspend fun setActiveSourceProfile(activeId: Long)

    @Query("DELETE FROM source_sensor_dna WHERE id = :id AND pipelineType != 'INTERNAL_LOCKED_CAMERA'")
    suspend fun deleteExternalSourceProfile(id: Long)

    // --- Target Camera DNA & Custom Recipes ---
    @Query("SELECT * FROM target_camera_dna ORDER BY sortOrder ASC, updatedAt DESC")
    fun observeAllTargetProfiles(): Flow<List<TargetCameraDnaEntity>>

    @Query("SELECT * FROM target_camera_dna ORDER BY sortOrder ASC, updatedAt DESC")
    suspend fun getAllTargetProfilesOnce(): List<TargetCameraDnaEntity>

    @Query("SELECT * FROM target_camera_dna WHERE id = :id LIMIT 1")
    suspend fun findTargetById(id: String): TargetCameraDnaEntity?

    @Insert(onConflict = OnConflictStrategy.REPLACE)
    suspend fun upsertTargetProfiles(profiles: List<TargetCameraDnaEntity>)

    @Insert(onConflict = OnConflictStrategy.REPLACE)
    suspend fun upsertTargetProfile(profile: TargetCameraDnaEntity)

    @Query("DELETE FROM target_camera_dna WHERE id = :id AND isBuiltIn = 0")
    suspend fun deleteCustomTargetProfile(id: String)

    // --- Personal Taste Vector ---
    @Query("SELECT * FROM personal_taste_profile WHERE id = 1 LIMIT 1")
    fun observePersonalTaste(): Flow<PersonalTasteEntity?>

    @Query("SELECT * FROM personal_taste_profile WHERE id = 1 LIMIT 1")
    suspend fun getPersonalTasteOnce(): PersonalTasteEntity?

    @Insert(onConflict = OnConflictStrategy.REPLACE)
    suspend fun upsertPersonalTaste(taste: PersonalTasteEntity)

    // --- Saved Edits History ---
    @Query("SELECT * FROM saved_edits ORDER BY createdAt DESC LIMIT 60")
    fun observeSavedEdits(): Flow<List<SavedEditEntity>>

    @Insert(onConflict = OnConflictStrategy.REPLACE)
    suspend fun insertSavedEdit(entry: SavedEditEntity): Long

    @Query("DELETE FROM saved_edits WHERE id = :id")
    suspend fun deleteSavedEdit(id: Long)
}
