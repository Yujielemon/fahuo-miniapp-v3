package com.jiejie.fahuo.app.service;

import com.fasterxml.jackson.databind.ObjectMapper;
import org.junit.jupiter.api.Test;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.datasource.DriverManagerDataSource;
import org.springframework.jdbc.datasource.DataSourceTransactionManager;

import static org.junit.jupiter.api.Assertions.assertFalse;

class Kuaidi100InterceptCallbackFailClosedTest {
    @Test
    void emptySaltRejectsCallback() {
        var ds = new DriverManagerDataSource("jdbc:mysql://localhost:3306/none", "x", "y");
        var svc = new Kuaidi100InterceptService(new JdbcTemplate(ds),
                new DataSourceTransactionManager(ds), null, null, new ObjectMapper(),
                "fahuo", "", "");
        assertFalse(svc.applyInterceptCallback(
                "{\"kuaidicom\":\"zhongtong\",\"kuaidinum\":\"123\",\"interceptResult\":1}", "anysign"));
    }
}
