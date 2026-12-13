package com.jiejie.fahuo.app.web;

import com.jiejie.fahuo.app.service.Kuaidi100CustomPrintService;
import com.jiejie.fahuo.app.service.Kuaidi100LabelService;
import com.jiejie.fahuo.app.service.PackageWaybillService;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.http.HttpStatus;
import org.springframework.http.MediaType;
import org.springframework.http.ResponseEntity;
import org.springframework.util.StringUtils;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;

import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.util.Locale;
import java.util.Map;

@RestController
public class Kuaidi100LabelCallbackController {
    private static final Logger log=LoggerFactory.getLogger(Kuaidi100LabelCallbackController.class);
    private final Kuaidi100LabelService labels;
    private final Kuaidi100CustomPrintService customPrint;
    private final PackageWaybillService packageWaybills;
    private final String salt;

    public Kuaidi100LabelCallbackController(Kuaidi100LabelService labels,
            Kuaidi100CustomPrintService customPrint, PackageWaybillService packageWaybills,
            @Value("${fahuo.logistics.kuaidi100.salt:}") String salt) {
        this.labels=labels;this.customPrint=customPrint;this.packageWaybills=packageWaybills;this.salt=salt==null?"":salt.trim();
    }

    @PostMapping(value="/api/v1/logistics/kuaidi100/label/callback",
            consumes=MediaType.APPLICATION_FORM_URLENCODED_VALUE,produces=MediaType.APPLICATION_JSON_VALUE)
    public ResponseEntity<Map<String,Object>> callback(
            @RequestParam(value="taskId",required=false) String taskId,
            @RequestParam(value="param",required=false) String param,
            @RequestParam(value="sign",required=false) String sign,
            @RequestParam(value="pushType",required=false) String pushType,
            @RequestParam(value="type",required=false) String type) {
        if(!StringUtils.hasText(taskId)||taskId.length()>64||!StringUtils.hasText(param)
                ||param.length()>65536||!StringUtils.hasText(sign)||sign.length()>128) {
            return ResponseEntity.badRequest().body(Map.of("result",false,"returnCode","400","message","回调参数无效"));
        }
        if(salt.isBlank()||!verify(param,sign,salt)) {
            log.warn("Rejected Kuaidi100 electronic-label callback due to invalid signature");
            return ResponseEntity.status(HttpStatus.UNAUTHORIZED)
                    .body(Map.of("result",false,"returnCode","401","message","签名验证失败"));
        }
        try {
            if(!labels.applyLabelCallback(taskId,param,pushType,type)) {
                if(packageWaybills!=null&&packageWaybills.applyLabelCallback(taskId,param,pushType,type))
                    return ResponseEntity.ok(Map.of("result",true,"returnCode","200","message","成功"));
                // V49: a print callback whose taskId is not a waybill task may
                // belong to a custom print (packing list) job. Answer it here
                // instead of 503, or the provider retries it up to 8 times.
                if(customPrint!=null&&customPrint.applyPrintCallback(taskId,param))
                    return ResponseEntity.ok(Map.of("result",true,"returnCode","200","message","成功"));
                return ResponseEntity.status(HttpStatus.SERVICE_UNAVAILABLE)
                        .body(Map.of("result",false,"returnCode","503","message","运单尚未登记，请稍后重试"));
            }
            return ResponseEntity.ok(Map.of("result",true,"returnCode","200","message","成功"));
        } catch(RuntimeException ex) {
            log.warn("Failed to process Kuaidi100 electronic-label callback",ex);
            return ResponseEntity.status(HttpStatus.INTERNAL_SERVER_ERROR)
                    .body(Map.of("result",false,"returnCode","500","message","处理失败，请重试"));
        }
    }

    static boolean verify(String param,String sign,String salt) {
        try {
            String expected=md5(param+salt);
            String actual=sign.trim().toLowerCase(Locale.ROOT);
            return MessageDigest.isEqual(expected.getBytes(StandardCharsets.UTF_8),actual.getBytes(StandardCharsets.UTF_8));
        } catch(RuntimeException ex) {
            return false;
        }
    }

    private static String md5(String value) {
        try {
            byte[] bytes=MessageDigest.getInstance("MD5").digest(value.getBytes(StandardCharsets.UTF_8));
            StringBuilder out=new StringBuilder(32);
            for(byte b:bytes)out.append(String.format("%02x",b));
            return out.toString();
        } catch(NoSuchAlgorithmException ex) {
            throw new IllegalStateException("MD5 unavailable",ex);
        }
    }
}
