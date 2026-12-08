package com.duoravens.accompanyu.character

import android.content.Context
import android.database.sqlite.SQLiteDatabase
import android.database.sqlite.SQLiteOpenHelper

/**
 * app 自己的库，只保存角色目录。
 */
class AppDb(context: Context) : SQLiteOpenHelper(context, "app.db", null, 1) {

    /**
     * 创建角色目录表。
     * @param db 正在初始化的数据库连接。
     */
    override fun onCreate(db: SQLiteDatabase) {
        db.execSQL(
            """
            CREATE TABLE characters (
                uuid         TEXT PRIMARY KEY,
                name         TEXT NOT NULL,
                profile_text TEXT NOT NULL,
                db_name      TEXT NOT NULL
            )
            """.trimIndent(),
        )
    }

    /**
     * 升级角色目录数据库。现有角色记录会随表重建而清空。
     * @param db 正在升级的数据库连接。
     * @param oldVersion 升级前的数据库版本。
     * @param newVersion 目标数据库版本。
     */
    override fun onUpgrade(db: SQLiteDatabase, oldVersion: Int, newVersion: Int) = reset(db)

    /**
     * 降级角色目录数据库。现有角色记录会随表重建而清空。
     * @param db 正在降级的数据库连接。
     * @param oldVersion 降级前的数据库版本。
     * @param newVersion 目标数据库版本。
     */
    override fun onDowngrade(db: SQLiteDatabase, oldVersion: Int, newVersion: Int) = reset(db)

    /**
     * 删除角色目录表及其中的记录，并创建空表。
     * @param db 正在切换版本的数据库连接。
     */
    private fun reset(db: SQLiteDatabase) {
        db.execSQL("DROP TABLE IF EXISTS characters")
        onCreate(db)
    }
}
