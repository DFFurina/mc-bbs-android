package com.bee.minebbs;

import com.bee.webshell.WebShellActivity;

/** MineBBS 客户端入口，只负责给出首页地址。 */
public class MainActivity extends WebShellActivity {
    @Override
    protected String getHomeUrl() {
        return "https://www.minebbs.com/";
    }

    @Override
    protected String getSiteName() {
        return "MineBBS";
    }
}
