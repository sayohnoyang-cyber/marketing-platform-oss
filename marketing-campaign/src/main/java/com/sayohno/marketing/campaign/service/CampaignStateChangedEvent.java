package com.sayohno.marketing.campaign.service;

/**
 * 活动状态或配置变更事件，用于解耦通知本地元数据缓存失效，避免服务间循环依赖。
 */
public record CampaignStateChangedEvent(long activityId) {
}
