package cn.ttplatform.wh.data.log;

import cn.ttplatform.wh.config.ServerProperties;
import cn.ttplatform.wh.data.support.AsyncFileOperator;
import cn.ttplatform.wh.support.Pool;
import lombok.extern.slf4j.Slf4j;

import java.io.File;
import java.nio.ByteBuffer;
import java.util.Arrays;
import java.util.List;

/**
 * @author Wang Hao
 * @date 2021/6/8 23:50
 */
@Slf4j
public class AsyncLogFile implements LogOperation {

    private final AsyncFileOperator fileOperator;
    private LogFileMetadataRegion logFileMetadataRegion;

    public AsyncLogFile(File file, ServerProperties properties, Pool<ByteBuffer> byteBufferPool, LogFileMetadataRegion logFileMetadataRegion) {
        this.logFileMetadataRegion = logFileMetadataRegion;
        this.fileOperator = new AsyncFileOperator(properties, byteBufferPool, file);
    }

    @Override
    public long append(Log log) {
        long offset = logFileMetadataRegion.getFileSize();
        byte[] command = log.getCommand();
        int contentLength = calContentLength(command);
        byte[] entry = new byte[LOG_HEADER_SIZE + contentLength];
        writeEntry(entry, 0, log, command, contentLength);
        fileOperator.appendBytes(offset, entry);
        logFileMetadataRegion.recordFileSize(offset + entry.length);
        logFileMetadataRegion.recordLastIndex(log.getIndex());
        return offset;
    }

    private int writeEntry(byte[] target, int position, Log log, byte[] command, int contentLength) {
        ByteBuffer buffer = ByteBuffer.wrap(target, position, LOG_HEADER_SIZE + contentLength);
        buffer.putInt(log.getIndex());
        buffer.putInt(log.getTerm());
        buffer.putInt(log.getType());
        buffer.putInt(contentLength);
        if (command != null) {
            buffer.putInt(command.length);
            buffer.put(command);
        }
        return position + LOG_HEADER_SIZE + contentLength;
    }

    @Override
    public long[] append(List<Log> logs) {
        long[] offsets = new long[logs.size()];
        int totalLength = 0;
        for (int i = 0; i < logs.size(); i++) {
            totalLength += LOG_HEADER_SIZE + calContentLength(logs.get(i).getCommand());
        }
        long base = logFileMetadataRegion.getFileSize();
        byte[] entries = new byte[totalLength];
        int position = 0;
        for (int i = 0; i < logs.size(); i++) {
            Log log = logs.get(i);
            offsets[i] = base + position;
            byte[] command = log.getCommand();
            int contentLength = calContentLength(command);
            position = writeEntry(entries, position, log, command, contentLength);
        }
        fileOperator.appendBytes(base, entries);
        logFileMetadataRegion.recordFileSize(base + totalLength);
        logFileMetadataRegion.recordLastIndex(logs.getLast().getIndex());
        return offsets;
    }

    @Override
    public void append(ByteBuffer byteBuffer, int length) {
        long fileSize = logFileMetadataRegion.getFileSize();
        fileOperator.appendBlock(fileSize, byteBuffer);
        logFileMetadataRegion.recordFileSize(fileSize + length);
    }

    @Override
    public Log getLog(long start, long end) {
        byte[] header = new byte[LOG_HEADER_SIZE];
        fileOperator.get(start, header);
        ByteBuffer input = ByteBuffer.wrap(header);
        int index = input.getInt();
        int term = input.getInt();
        int type = input.getInt();
        int contentLength = input.getInt();
        byte[] cmd = null;
        if (contentLength > 0) {
            byte[] content = new byte[contentLength];
            fileOperator.get(start + LOG_HEADER_SIZE, content);
            ByteBuffer contentBuffer = ByteBuffer.wrap(content);
            int cmdLength = contentBuffer.getInt();
            cmd = new byte[cmdLength];
            contentBuffer.get(cmd);
        }
        return LogFactory.createEntry(type, term, index, cmd);
    }

    @Override
    public void loadLogsIntoList(long start, long end, List<Log> res) {
        int length = (int) (end - start);
        if (length <= 0) {
            return;
        }
        byte[] data = new byte[length];
        fileOperator.get(start, data);
        ByteBuffer input = ByteBuffer.wrap(data);
        while (input.remaining() >= LOG_HEADER_SIZE) {
            int index = input.getInt();
            int term = input.getInt();
            int type = input.getInt();
            int contentLength = input.getInt();
            byte[] cmd = null;
            if (contentLength == 0) {
                cmd = null;
            } else {
                int cmdLength = input.getInt();
                cmd = new byte[cmdLength];
                input.get(cmd);
                input.position(input.position() + contentLength - Integer.BYTES - cmdLength);
            }
            res.add(LogFactory.createEntry(type, term, index, cmd));
        }
    }

    @Override
    public ByteBuffer[] read() {
        return fileOperator.readBytes(0L, logFileMetadataRegion.getFileSize());
    }

    @Override
    public void transferTo(long offset, LogOperation logOperation) {
        ByteBuffer[] buffers = fileOperator.readBytes(offset, logFileMetadataRegion.getFileSize());
        Arrays.stream(buffers).forEach(buffer -> logOperation.append(buffer, buffer.limit()));
    }

    @Override
    public void exchangeLogFileMetadataRegion(LogFileMetadataRegion logFileMetadataRegion) {
        logFileMetadataRegion.copyFrom(this.logFileMetadataRegion);
        this.logFileMetadataRegion.clear();
        this.logFileMetadataRegion = logFileMetadataRegion;
    }

    @Override
    public void removeAfter(long offset) {
        fileOperator.truncate(offset, logFileMetadataRegion.getFileSize());
        logFileMetadataRegion.recordFileSize(offset);
    }

    @Override
    public void close() {
        fileOperator.close();
    }

    @Override
    public long size() {
        return logFileMetadataRegion.getFileSize();
    }

    @Override
    public boolean isEmpty() {
        return logFileMetadataRegion.getFileSize() <= 0;
    }


}
