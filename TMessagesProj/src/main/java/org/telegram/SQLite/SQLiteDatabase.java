/*
 * This is the source code of Telegram for Android v. 5.x.x.
 * It is licensed under GNU GPL v. 2 or later.
 * You should have received a copy of the license in this archive (see LICENSE).
 *
 * Copyright Nikolai Kudashov, 2013-2018.
 */

package org.telegram.SQLite;

import org.telegram.messenger.BuildVars;
import org.telegram.messenger.FileLog;
import org.telegram.messenger.ApplicationLoader;

public class SQLiteDatabase {

	private final long sqliteHandle;

	private boolean isOpen;
    private boolean inTransaction;

	public long getSQLiteHandle() {
		return sqliteHandle;
	}

	public SQLiteDatabase(String fileName) throws SQLiteException {
		sqliteHandle = opendb(fileName, ApplicationLoader.getFilesDirFixed().getPath());
		isOpen = true;
	}

	private static Boolean encrypts;

	/** Phogram: whether the native library is SQLCipher, so that a database can be encrypted. */
	public static synchronized boolean canEncrypt() {
		if (encrypts == null) {
			boolean result = false;
			try {
				SQLiteDatabase probe = new SQLiteDatabase(":memory:");
				try {
					SQLiteCursor cursor = probe.queryFinalized("PRAGMA cipher_version");
					try {
						result = cursor.next();
					} finally {
						cursor.dispose();
					}
				} finally {
					probe.close();
				}
			} catch (SQLiteException e) {
				FileLog.e(e);
			}
			encrypts = result;
		}
		return encrypts;
	}

	/**
	 * Phogram: opens the file encrypted with the key, by SQLCipher, or plain where the key is null. Fails, rather than
	 * use the file, when the library is not SQLCipher or the key is not the file's.
	 */
	public SQLiteDatabase(String fileName, byte[] key) throws SQLiteException {
		this(fileName);
		if (key == null) {
			return;
		}
		try {
			StringBuilder hex = new StringBuilder(key.length * 2);
			for (byte b : key) {
				hex.append(Character.forDigit((b >> 4) & 0xf, 16)).append(Character.forDigit(b & 0xf, 16));
			}
			executeFast("PRAGMA key = \"x'" + hex + "'\"").stepThis().dispose();
			SQLiteCursor cursor = queryFinalized("PRAGMA cipher_version");
			try {
				if (!cursor.next()) {
					// Plain SQLite takes an unknown pragma without a word, and would write the data as it is.
					throw new SQLiteException("the library is not SQLCipher");
				}
			} finally {
				cursor.dispose();
			}
			// Reads the first page: with another key, "file is not a database".
			executeInt("SELECT count(*) FROM sqlite_master");
		} catch (SQLiteException | RuntimeException e) {
			close();
			throw e;
		}
	}

	public boolean tableExists(String tableName) throws SQLiteException {
		checkOpened();
		String s = "SELECT rowid FROM sqlite_master WHERE type='table' AND name=?;";
		return executeInt(s, tableName) != null;
	}

    public SQLitePreparedStatement executeFast(String sql) throws SQLiteException {
        return new SQLitePreparedStatement(this, sql);
    }

	public Integer executeInt(String sql, Object... args) throws SQLiteException {
		checkOpened();
		SQLiteCursor cursor = queryFinalized(sql, args);
		try {
			if (!cursor.next()) {
				return null;
			}
			return cursor.intValue(0);
		} finally {
			cursor.dispose();
		}
	}

	public void explainQuery(String sql, Object... args) throws SQLiteException {
		checkOpened();
		SQLiteCursor cursor = new SQLitePreparedStatement(this, "EXPLAIN QUERY PLAN " + sql).query(args);
		while (cursor.next()) {
			int count = cursor.getColumnCount();
			StringBuilder builder = new StringBuilder();
			for (int a = 0; a < count; a++) {
			    builder.append(cursor.stringValue(a)).append(", ");
            }
            FileLog.d("EXPLAIN QUERY PLAN " + builder.toString());
		}
		cursor.dispose();
	}

	public SQLiteCursor queryFinalized(String sql, Object... args) throws SQLiteException {
		checkOpened();
		return new SQLitePreparedStatement(this, sql).query(args);
	}

	public void close() {
		if (isOpen) {
			try {
                commitTransaction();
				closedb(sqliteHandle);
			} catch (SQLiteException e) {
				if (BuildVars.LOGS_ENABLED) {
					FileLog.e(e.getMessage(), e);
				}
			}
			isOpen = false;
		}
	}

	void checkOpened() throws SQLiteException {
		if (!isOpen) {
			throw new SQLiteException("Database closed");
		}
	}

	public void finalize() throws Throwable {
        super.finalize();
		close();
	}

    public void beginTransaction() throws SQLiteException {
        if (inTransaction) {
			if (BuildVars.DEBUG_PRIVATE_VERSION) {
				throw new SQLiteException("database already in transaction");
			} else {
				commitTransaction();
			}
        }
        inTransaction = true;
        beginTransaction(sqliteHandle);
    }

    public void commitTransaction() {
        if (!inTransaction) {
            return;
        }
        inTransaction = false;
        commitTransaction(sqliteHandle);
    }

	native long opendb(String fileName, String tempDir) throws SQLiteException;
	native void closedb(long sqliteHandle) throws SQLiteException;
    native void beginTransaction(long sqliteHandle);
    native void commitTransaction(long sqliteHandle);
}
