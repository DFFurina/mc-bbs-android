package com.bee.klpbbs;

import com.bee.webshell.WebShellActivity;

/** 苦力怕论坛客户端入口，只负责给出首页地址。 */
public class MainActivity extends WebShellActivity {
    @Override
    protected String getHomeUrl() {
        return "https://klpbbs.com/";
    }

    @Override
    protected String getSiteName() {
        return "苦力怕论坛";
    }
}
