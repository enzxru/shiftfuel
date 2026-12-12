package com.shiftfuel.app;

import android.graphics.Color;
import android.os.Bundle;
import android.widget.TextView;

import androidx.appcompat.app.AppCompatActivity;

/**
 * Shown from the Health Connect permission screen. Explains the read, and nothing else.
 */
public class PermissionsRationaleActivity extends AppCompatActivity {

    @Override
    protected void onCreate(Bundle savedInstanceState) {
        super.onCreate(savedInstanceState);
        TextView text = new TextView(this);
        int pad = (int) (24 * getResources().getDisplayMetrics().density);
        text.setPadding(pad, pad * 2, pad, pad);
        text.setTextColor(Color.parseColor("#f4f4f5"));
        text.setBackgroundColor(Color.parseColor("#0a0a0b"));
        text.setTextSize(16f);
        text.setLineSpacing(0f, 1.3f);
        text.setText(
                "ShiftFuel reads Samsung Health through Health Connect while this app is open. "
                        + "That includes steps, distance, floors, activity calories, exercise, "
                        + "heart rate, sleep, weight, and the other types you allow, such as "
                        + "oxygen, blood pressure, and height. It checks again about every "
                        + "30 seconds while you are looking at it, and again when you come back.\n\n"
                        + "ShiftFuel saves that day's steps, calories, and workouts on the log "
                        + "for the same date. It does not upload them, does not read them in "
                        + "the background, and does not write meals or those readings back "
                        + "to Health Connect.\n\n"
                        + "Samsung Health shares a type only after you allow it: Samsung Health, "
                        + "Settings, Health Connect, then turn on each type you want here."
        );
        setContentView(text);
    }
}
