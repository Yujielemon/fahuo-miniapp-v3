package com.jiejie.fahuo.app.wechat;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Component;
import java.net.URI;
import java.net.URLEncoder;
import java.net.http.*;
import java.nio.charset.StandardCharsets;
import java.time.*;
import java.util.*;
@Component
public class WechatLogisticsHttpClient implements WechatLogisticsGateway {
    private final boolean enabled;
    private final String appId,secret;
    private final ObjectMapper json=new ObjectMapper();
    private final HttpClient http=HttpClient.newBuilder().connectTimeout(Duration.ofSeconds(5)).followRedirects(HttpClient.Redirect.NEVER).build();
    private String token;
    private Instant expires=Instant.EPOCH;
    public WechatLogisticsHttpClient(@Value("${fahuo.logistics.wechat-enabled:false}") boolean enabled,
        @Value("${fahuo.consumer.wechat.app-id:}") String appId,@Value("${fahuo.consumer.wechat.app-secret:}") String secret){
        this.enabled=enabled;this.appId=appId;this.secret=secret;
    }
    public boolean enabled(){return enabled&&!appId.isBlank()&&!secret.isBlank();}
    private synchronized String token(){
        if(!enabled())throw new IllegalStateException("物流查询未启用");
        if(token!=null&&Instant.now().isBefore(expires))return token;
        JsonNode r=post("/cgi-bin/stable_token",Map.of("grant_type","client_credential","appid",appId,"secret",secret,"force_refresh",false));
        if(!r.path("access_token").isTextual()||r.path("access_token").asText().isBlank()||r.path("expires_in").asLong(0)<=120)throw new IllegalStateException("微信凭证获取失败");
        token=r.path("access_token").asText();expires=Instant.now().plusSeconds(Math.min(7200,r.path("expires_in").asLong())-90);
        return token;
    }
    private JsonNode post(String path,Map<String,?> payload){
        try{
            HttpRequest req=HttpRequest.newBuilder(URI.create("https://api.weixin.qq.com"+path)).timeout(Duration.ofSeconds(15))
                .header("Content-Type","application/json").POST(HttpRequest.BodyPublishers.ofString(json.writeValueAsString(payload))).build();
            HttpResponse<byte[]> response=http.send(req,HttpResponse.BodyHandlers.ofByteArray());
            if(response.statusCode()!=200||response.body().length>1024*1024)throw new IllegalStateException();
            JsonNode data=json.readTree(response.body());
            if(!data.isObject()||data.path("errcode").asInt(0)!=0)throw new IllegalStateException();
            return data;
        }catch(InterruptedException e){Thread.currentThread().interrupt();throw new IllegalStateException("微信物流请求中断");}
        catch(Exception e){throw new IllegalStateException("微信物流查询失败");}
    }
    @Override public List<Track> path(String orderNo,String openid,String deliveryId,String waybillId){
        String current=token();
        JsonNode result=post("/cgi-bin/express/business/path/get?access_token="+URLEncoder.encode(current,StandardCharsets.UTF_8),
            Map.of("order_id",orderNo,"openid",openid,"delivery_id",deliveryId,"waybill_id",waybillId));
        return parsePath(result,openid,deliveryId,waybillId);
    }
    public static List<Track> parsePath(JsonNode r,String openid,String deliveryId,String waybillId){
        if(!openid.equals(r.path("openid").asText())||!deliveryId.equals(r.path("delivery_id").asText())||!waybillId.equals(r.path("waybill_id").asText()))
            throw new IllegalStateException("运单身份不一致");
        JsonNode list=r.path("path_item_list");
        if(!list.isArray()||list.size()>200||r.path("path_item_num").asInt(-1)!=list.size())throw new IllegalStateException("轨迹数据无效");
        List<Track> tracks=new ArrayList<>();
        for(JsonNode item:list){
            long time=item.path("action_time").asLong(0);
            int type=item.path("action_type").asInt(-1);
            if(time<=0||time>Instant.now().plusSeconds(86400).getEpochSecond()||type<0)throw new IllegalStateException("轨迹节点无效");
            // Do not store raw messages (they may contain driver phone and addresses).
            String desc=switch(type){case 100001->"已揽收";case 100002->"揽收失败";case 100003->"已分配快递员";case 200001->"运输中";case 300001->"派送动态";case 300002->"开始派送";case 300003->"物流平台报告签收";case 300004->"签收失败";case 400001->"运单取消";case 400002->"运单滞留";default->"物流状态更新";};
            tracks.add(new Track(time,type,desc));
        }
        return tracks.stream().distinct().sorted(Comparator.comparingLong(Track::time).reversed()).toList();
    }
}
