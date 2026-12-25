package nep.timeline.cirno.services;

import android.system.ErrnoException;

import java.io.File;
import java.io.IOException;
import java.io.InterruptedIOException;
import java.net.SocketAddress;
import java.nio.ByteBuffer;
import java.nio.charset.StandardCharsets;
import java.util.HashMap;
import java.util.Map;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;

import nep.timeline.cirno.GlobalVars;
import nep.timeline.cirno.log.Log;
import nep.timeline.cirno.netlink.NetlinkClient;
import nep.timeline.cirno.netlink.NetlinkSocketAddress;
import nep.timeline.cirno.threads.Handlers;
import nep.timeline.cirno.utils.StringUtils;

public class BinderService {
    private final static ExecutorService executorService = Executors.newSingleThreadExecutor();
    public static boolean received = false;
    private static boolean isRunning = false;
    private static final int NETLINK_UNIT_DEFAULT = 22;
    private static final int NETLINK_UNIT_MAX = 26;
    private static final long MAX_READ_ERROR_BACKOFF_MS = 30_000L;

    private static Map<String, String> parseParams(String message) {
        Map<String, String> map = new HashMap<>();
        for (String keyValue : message.split(",")) {
            String[] split = keyValue.split("=");
            if (split.length == 2)
                map.put(split[0].trim(), split[1].trim());
        }

        return map;
    }

    public static void start(ClassLoader classLoader) {
        if (isRunning)
            return;

        executorService.execute(() -> {
            try {
                int netlinkUnit;
                int configNetlinkUnit = GlobalVars.globalSettings.netlinkUnit;
                if (configNetlinkUnit >= NETLINK_UNIT_DEFAULT && configNetlinkUnit <= NETLINK_UNIT_MAX) {
                    netlinkUnit = configNetlinkUnit;
                } else {
                    File dir = new File("/proc/rekernel");
                    if (dir.exists()) {
                        File[] files = dir.listFiles();
                        if (files == null) {
                            Log.e("找不到ReKernel单元");
                            return;
                        }
                        File unitFile = files[0];
                        netlinkUnit = StringUtils.StringToInteger(unitFile.getName());
                    } else netlinkUnit = NETLINK_UNIT_DEFAULT;
                }

                try (NetlinkClient netlinkClient = new NetlinkClient(classLoader, netlinkUnit)) {
                    if (!netlinkClient.getMDescriptor().valid()) {
                        Log.e("无法连接至ReKernel服务器");
                        return;
                    }

                    netlinkClient.bind((SocketAddress) new NetlinkSocketAddress(100).toInstance());

                    isRunning = true;

                    Log.i("已连接至ReKernel, " + netlinkUnit + "#100");

                    long readErrorBackoffMs = 250L;
                    while (true) {
                        try {
                            ByteBuffer byteBuffer = netlinkClient.recvMessage();
                            if (byteBuffer == null || !byteBuffer.hasRemaining()) {
                                // 零长度数据报可能由异常内核端反复送达；不能让 system_server 空转。
                                Thread.sleep(readErrorBackoffMs);
                                readErrorBackoffMs = Math.min(MAX_READ_ERROR_BACKOFF_MS, readErrorBackoffMs * 2L);
                                continue;
                            }
                            String data = new String(byteBuffer.array(), byteBuffer.position(), byteBuffer.limit(), StandardCharsets.UTF_8);
                            if (!data.isEmpty()) {
                                int typeIndex = data.indexOf("type");
                                int endIndex = data.lastIndexOf(';');
                                if (typeIndex < 0 || endIndex <= typeIndex) {
                                    Log.w("忽略格式错误的 ReKernel netlink 消息");
                                    continue;
                                }
                                Map<String, String> params = parseParams(data.substring(typeIndex, endIndex));
                                String messageType = params.get("type");
                                if (messageType == null || messageType.isEmpty()) {
                                    Log.w("忽略缺少 type 的 ReKernel netlink 消息");
                                    continue;
                                }
                                if (!received) {
                                    Log.i("成功接收到来自ReKernel的消息");
                                    received = true;
                                }
                                Handlers.rekernel.post(() -> {
                                    String type = params.get("type");
                                    if ("Binder".equals(type)) {
                                        String bindertype = params.get("bindertype");
                                        String onewayText = params.get("oneway");
                                        String targetText = params.get("target");
                                        if (onewayText == null || targetText == null)
                                            return;
                                        int oneway;
                                        int targetUid;
                                        try {
                                            oneway = StringUtils.StringToInteger(onewayText);
                                            targetUid = StringUtils.StringToInteger(targetText);
                                        } catch (RuntimeException ignored) {
                                            return;
                                        }
                                        if (!BinderWakePolicy.shouldHandleLegacyEvent(oneway, bindertype))
                                            return;
                                        RekernelXService.handleBinderWakeEvent(targetUid,
                                                "旧ReKernel Binder(" + (oneway == 1 ? "ASYNC" : "SYNC")
                                                        + "), 类型: " + bindertype);
                                    }
                                });
                            }
                            readErrorBackoffMs = 250L;
                        } catch (ErrnoException | InterruptedIOException e) {
                            Log.w("ReKernel netlink 读取失败，退避 " + readErrorBackoffMs + "ms: " + e.getMessage());
                            try {
                                Thread.sleep(readErrorBackoffMs);
                            } catch (InterruptedException interrupted) {
                                Thread.currentThread().interrupt();
                                break;
                            }
                            readErrorBackoffMs = Math.min(MAX_READ_ERROR_BACKOFF_MS, readErrorBackoffMs * 2L);
                        } catch (NumberFormatException ignored) {
                            try {
                                Thread.sleep(readErrorBackoffMs);
                            } catch (InterruptedException interrupted) {
                                Thread.currentThread().interrupt();
                                break;
                            }
                            readErrorBackoffMs = Math.min(MAX_READ_ERROR_BACKOFF_MS, readErrorBackoffMs * 2L);
                        } catch (Exception e) {
                            Log.e("ReKernel", e);
                            try {
                                Thread.sleep(readErrorBackoffMs);
                            } catch (InterruptedException interrupted) {
                                Thread.currentThread().interrupt();
                                break;
                            }
                            readErrorBackoffMs = Math.min(MAX_READ_ERROR_BACKOFF_MS, readErrorBackoffMs * 2L);
                        }
                    }
                }
            } catch (ErrnoException | IOException e) {
                Log.e("无法连接至ReKernel服务器");
            } catch (Throwable throwable) {
                Log.e("ReKernel", throwable);
            }
        });
    }
}
