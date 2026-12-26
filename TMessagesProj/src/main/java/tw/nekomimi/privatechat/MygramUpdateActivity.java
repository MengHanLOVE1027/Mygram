package tw.nekomimi.privatechat;

import android.app.Activity;
import android.os.Bundle;
import android.widget.Toast;

/** Transparent trampoline activity used by the update notification. */
public class MygramUpdateActivity extends Activity {
    @Override
    protected void onCreate(Bundle savedInstanceState) {
        super.onCreate(savedInstanceState);
        if (!PrivateSession.INSTANCE.isLoggedIn(this)) {
            Toast.makeText(this, MygramStrings.pick("请先登录 Mygram 账号", "Please sign in to Mygram first"), Toast.LENGTH_SHORT).show();
            finish();
            return;
        }
        MygramUpdater.check(this, true);
    }
}