package com.lasertag.ar;

import android.os.Bundle;
import android.view.WindowManager;
import com.getcapacitor.BridgeActivity;

public class MainActivity extends BridgeActivity {
    @Override
    public void onCreate(Bundle savedInstanceState) {
        registerPlugin(WsServerPlugin.class);
        super.onCreate(savedInstanceState);
        // Mantener la pantalla encendida durante la partida (el anfitrion es tambien el servidor)
        getWindow().addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON);
    }
}
