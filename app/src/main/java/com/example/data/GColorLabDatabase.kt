package com.example.data

import android.content.Context
import androidx.room.Database
import androidx.room.Room
import androidx.room.RoomDatabase
import androidx.room.migration.Migration
import androidx.sqlite.db.SupportSQLiteDatabase

@Database(
    entities = [
        SourceSensorDnaEntity::class,
        TargetCameraDnaEntity::class,
        PersonalTasteEntity::class,
        SavedEditEntity::class
    ],
    version = 3,
    exportSchema = false
)
abstract class GColorLabDatabase : RoomDatabase() {
    abstract fun dao(): GColorLabDao

    companion object {
        val MIGRATION_1_2 = object : Migration(1, 2) {
            override fun migrate(db: SupportSQLiteDatabase) {
                db.execSQL(
                    "ALTER TABLE source_sensor_dna ADD COLUMN haloOvershootIndex REAL NOT NULL DEFAULT 0.35"
                )
                db.execSQL(
                    "ALTER TABLE source_sensor_dna ADD COLUMN microVarianceDeficit REAL NOT NULL DEFAULT 0.25"
                )
                db.execSQL(
                    "ALTER TABLE source_sensor_dna ADD COLUMN skinBiasDeltaL REAL NOT NULL DEFAULT 0.0"
                )
                db.execSQL(
                    "ALTER TABLE source_sensor_dna ADD COLUMN skinBiasDeltaChroma REAL NOT NULL DEFAULT 0.0"
                )
                db.execSQL(
                    "UPDATE source_sensor_dna SET skinHueCenterDeg = 52.0 WHERE sampleCount = 0 AND skinHueCenterDeg BETWEEN 24.0 AND 28.0"
                )
                db.execSQL(
                    "ALTER TABLE target_camera_dna ADD COLUMN regularizationLambda REAL NOT NULL DEFAULT 0.38"
                )
            }
        }

        val MIGRATION_2_3 = object : Migration(2, 3) {
            override fun migrate(db: SupportSQLiteDatabase) {
                db.execSQL(
                    "ALTER TABLE target_camera_dna ADD COLUMN savedOpticalFrameStamp INTEGER NOT NULL DEFAULT 0"
                )
                db.execSQL(
                    "ALTER TABLE target_camera_dna ADD COLUMN savedApplySignatureTaste INTEGER NOT NULL DEFAULT 0"
                )
                db.execSQL(
                    "ALTER TABLE saved_edits ADD COLUMN sourceInputUri TEXT NOT NULL DEFAULT ''"
                )
                db.execSQL(
                    "ALTER TABLE saved_edits ADD COLUMN targetProfileId TEXT NOT NULL DEFAULT ''"
                )
                db.execSQL(
                    "ALTER TABLE saved_edits ADD COLUMN slidersJson TEXT NOT NULL DEFAULT ''"
                )
            }
        }

        @Volatile
        private var INSTANCE: GColorLabDatabase? = null

        fun getInstance(context: Context): GColorLabDatabase {
            return INSTANCE ?: synchronized(this) {
                INSTANCE ?: Room.databaseBuilder(
                    context.applicationContext,
                    GColorLabDatabase::class.java,
                    "gcolorlab_optical_vault.db"
                )
                    .addMigrations(MIGRATION_1_2, MIGRATION_2_3)
                    .fallbackToDestructiveMigrationOnDowngrade(dropAllTables = true)
                    .build()
                    .also { INSTANCE = it }
            }
        }
    }
}
