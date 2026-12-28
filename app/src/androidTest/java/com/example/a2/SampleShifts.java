package com.example.a2;

import android.content.ContentProvider;
import android.content.ContentValues;
import android.database.Cursor;
import android.database.MatrixCursor;
import android.net.Uri;
import java.util.TimeZone;

/** A made-up rota: four days on, two days off. (Java, because this runs in the test app's own process, which has no Kotlin library.) */
public class SampleShifts extends ContentProvider {
    private static final long DAY = 86_400_000L;
    private static final long MINUTE = 60_000L;

    @Override
    public Cursor query(Uri uri, String[] columns, String where, String[] args, String order) {
        TimeZone zone = TimeZone.getDefault();
        long now = System.currentTimeMillis();
        long today = Math.floorDiv(now + zone.getOffset(now), DAY);
        if (uri.getPath() != null && uri.getPath().startsWith("/covered")) {
            MatrixCursor days = new MatrixCursor(new String[] {"day"});
            for (long day = today - 35; day <= today + 27; day++) days.addRow(new Object[] {day});
            return days;
        }
        MatrixCursor shifts = new MatrixCursor(new String[] {"startUtc", "endUtc", "zone"});
        for (long day = today - 35; day <= today + 27; day++) {
            long turn = Math.floorMod(day - today, 6L);
            if (turn == 3 || turn == 4) continue;
            boolean early = turn == 1 || turn == 5;
            long midnight = day * DAY - zone.getOffset(day * DAY);
            shifts.addRow(new Object[] {midnight + (early ? 480 : 750) * MINUTE, midnight + (early ? 990 : 1260) * MINUTE, zone.getID()});
        }
        return shifts;
    }

    @Override public boolean onCreate() { return true; }
    @Override public String getType(Uri uri) { return null; }
    @Override public Uri insert(Uri uri, ContentValues values) { return null; }
    @Override public int delete(Uri uri, String where, String[] args) { return 0; }
    @Override public int update(Uri uri, ContentValues values, String where, String[] args) { return 0; }
}
