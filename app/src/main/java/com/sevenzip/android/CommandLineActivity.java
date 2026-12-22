package com.sevenzip.android;

import android.app.Activity;
import android.os.Bundle;
import android.os.Environment;
import android.text.TextUtils;
import android.view.View;
import android.widget.Button;
import android.widget.EditText;
import android.widget.ProgressBar;
import android.widget.ScrollView;
import android.widget.TextView;

import java.util.ArrayList;
import java.util.List;

/**
 * A minimal terminal for the ported engine: whatever you would type after
 * "7zz" on the desktop works here (l / x / a / t / i / b / h ...).
 */
public class CommandLineActivity extends Activity {

    private EditText etArgs;
    private TextView tvOut;
    private ProgressBar pb;
    private ScrollView sv;
    private SevenZip.Job job;
    private final StringBuilder buffer = new StringBuilder();

    @Override
    protected void onCreate(Bundle savedInstanceState) {
        super.onCreate(savedInstanceState);
        setContentView(R.layout.activity_cmdline);

        etArgs = findViewById(R.id.etArgs);
        tvOut = findViewById(R.id.tvOut);
        pb = findViewById(R.id.pbCmd);
        sv = findViewById(R.id.svOut);
        Button btnRun = findViewById(R.id.btnRun);
        Button btnClear = findViewById(R.id.btnClear);

        etArgs.setText("i");
        btnClear.setOnClickListener(new View.OnClickListener() {
            @Override
            public void onClick(View v) {
                buffer.setLength(0);
                tvOut.setText("");
            }
        });
        btnRun.setOnClickListener(new View.OnClickListener() {
            @Override
            public void onClick(View v) {
                run();
            }
        });
    }

    private void run() {
        if (job != null) {
            Ui.toast(this, "仍有命令在运行");
            return;
        }
        List<String> args = tokenize(etArgs.getText().toString());
        if (args.isEmpty()) {
            Ui.toast(this, "请输入命令");
            return;
        }
        args.add("-sccUTF-8");
        buffer.append("\n$ 7zz ").append(TextUtils.join(" ", args)).append('\n');
        tvOut.setText(buffer);

        pb.setIndeterminate(true);
        job = new SevenZip.Job(args.toArray(new String[0]), new SevenZip.Listener() {
            @Override
            public void onLine(String line) {
                buffer.append(line).append('\n');
                if (buffer.length() > 400_000) {
                    buffer.delete(0, buffer.length() - 200_000);
                }
                tvOut.setText(buffer);
                sv.post(new Runnable() {
                    @Override
                    public void run() {
                        sv.fullScroll(View.FOCUS_DOWN);
                    }
                });
            }

            @Override
            public void onProgress(int percent, String currentFile) {
                if (percent >= 0) {
                    pb.setIndeterminate(false);
                    pb.setProgress(percent);
                }
                if (currentFile != null && !currentFile.isEmpty()) {
                    buffer.append("  · ").append(currentFile).append('\n');
                    tvOut.setText(buffer);
                }
            }

            @Override
            public void onDone(int exitCode, String fullLog) {
                job = null;
                pb.setIndeterminate(false);
                pb.setProgress(0);
                buffer.append("\n[退出码 ").append(exitCode).append("]\n");
                tvOut.setText(buffer);
            }
        });
        job.start();
    }

    /** Splits a command line honouring double quotes. */
    private static List<String> tokenize(String s) {
        List<String> out = new ArrayList<>();
        StringBuilder cur = new StringBuilder();
        boolean quote = false;
        for (int i = 0; i < s.length(); i++) {
            char c = s.charAt(i);
            if (c == '"') {
                quote = !quote;
            } else if (Character.isWhitespace(c) && !quote) {
                if (cur.length() > 0) {
                    out.add(cur.toString());
                    cur.setLength(0);
                }
            } else {
                cur.append(c);
            }
        }
        if (cur.length() > 0) {
            out.add(cur.toString());
        }
        return out;
    }

    @Override
    protected void onDestroy() {
        super.onDestroy();
        if (job != null) {
            job.cancel();
        }
    }
}
