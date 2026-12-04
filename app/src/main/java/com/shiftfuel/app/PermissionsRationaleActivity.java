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
                "ShiftFuel reads today's step count and exercise sessions from Health Connect "
                        + "while the app is open. Those numbers sit next to the Control, Tour, "
                        + "and Patrol modes.\n\n"
                        + "ShiftFuel does not upload them, does not read them in the background, "
                        + "and does not write meals back to Health Connect.\n\n"
                        + "Samsung Health shares steps only after you allow it: Samsung Health, "
                        + "Settings, Health Connect, then Steps and Exercise."
        );
        setContentView(text);
    }
}
