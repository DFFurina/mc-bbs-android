package com.bee.github;

import com.bee.webshell.WebShellActivity;

/** GitHub 客户端入口，只负责给出首页地址。 */
public class MainActivity extends WebShellActivity {
    @Override
    protected String getHomeUrl() {
        return "https://github.com/";
    }

    @Override
    protected String getSiteName() {
        return "GitHub";
    }
}
