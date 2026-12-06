package com.jiejie.fahuo.app.wechat;
import java.util.List;
public interface WechatLogisticsGateway {
    boolean enabled();
    List<Track> path(String orderNo,String openid,String deliveryId,String waybillId);
    record Track(long time,int type,String description){}
}
