package oldlib.dalvik.system;

import android.os.Build;
import android.system.Os;
import android.system.OsConstants;
import java.io.File;
import java.io.FileDescriptor;
import java.lang.reflect.Field;
import java.lang.reflect.InvocationTargetException;
import java.lang.reflect.Method;
import java.nio.ByteBuffer;
import java.nio.ByteOrder;
import java.util.Arrays;
import dalvik.system.BaseDexClassLoader;

// Support Android 5-7.1
public class InMemoryDexLoaderCore extends BaseDexClassLoader {
    private static final int MAP_ANONYMOUS = 0x20;
    private static final FileDescriptor NO_FILE_DESCRIPTOR = new FileDescriptor();

    private Object mCookie;
    private long[] mInternalCookie;
    private long[] mMappedSizes;

    private static final int pointerSize;
    private static final int headerOffset;
    private static final byte[] templateBytes = new byte[256];
    private static final Method defineClassNativeMethod;
    private static final Method peekByteArrayMethod;
    private static final Method pokeByteArrayMethod;
    private static final int defineMode;

    static {
        try {
            Class<?> vmRuntimeClass = Class.forName("dalvik.system.VMRuntime");
            Object vmRuntime = vmRuntimeClass.getDeclaredMethod("getRuntime").invoke(null);
            pointerSize = (boolean) vmRuntimeClass.getDeclaredMethod("is64Bit").invoke(vmRuntime) ? 8 : 4;    
            Class<?> dexFileClass = Class.forName("dalvik.system.DexFile");
            Method defineMethod;
            int mode;
            if (Build.VERSION.SDK_INT == 21) {
                defineMethod = dexFileClass.getDeclaredMethod("defineClassNative", String.class, ClassLoader.class, long.class);
                mode = 1;
            } else if (Build.VERSION.SDK_INT <= 23) {
                defineMethod = dexFileClass.getDeclaredMethod("defineClassNative", String.class, ClassLoader.class, Object.class);
                mode = 2;
            } else {
                defineMethod = dexFileClass.getDeclaredMethod("defineClassNative", String.class, ClassLoader.class, Object.class, dexFileClass);
                mode = 3;
            }
            defineMethod.setAccessible(true);
            defineClassNativeMethod = defineMethod;
            defineMode = mode;
            
            Class<?> memoryClass = Class.forName("libcore.io.Memory");
            peekByteArrayMethod = memoryClass.getDeclaredMethod("peekByteArray", long.class, byte[].class, int.class, int.class);
            pokeByteArrayMethod = memoryClass.getDeclaredMethod("pokeByteArray", long.class, byte[].class, int.class, int.class);
            Object pathList = getField(BaseDexClassLoader.class, InMemoryDexLoaderCore.class.getClassLoader(), "pathList");
            Object[] elements = (Object[]) getField(pathList.getClass(), pathList, "dexElements");
            Object dexFile = null;
            for (Object element : elements) {
                dexFile = getField(element.getClass(), element, "dexFile");
                if (dexFile != null) break;
            }
 
            Object rawCookie = getField(dexFile.getClass(), dexFile, "mCookie");
            long templateDexPointer;
            if (Build.VERSION.SDK_INT == 21) {
                ByteBuffer temporaryBuffer = ByteBuffer.wrap(templateBytes).order(ByteOrder.nativeOrder());
                peekByteArrayMethod.invoke(null, (Long) rawCookie, templateBytes, 0, pointerSize);
                peekByteArrayMethod.invoke(null, getPointer(temporaryBuffer, 0), templateBytes, 0, pointerSize);
                templateDexPointer = getPointer(temporaryBuffer, 0);
            } else if (Build.VERSION.SDK_INT <= 23) {
                templateDexPointer = ((long[]) rawCookie)[0];
            } else {
                templateDexPointer = ((long[]) rawCookie)[1];
            }      
            peekByteArrayMethod.invoke(null, templateDexPointer, templateBytes, 0, 160);
            ByteBuffer templateBuffer = ByteBuffer.wrap(templateBytes).order(ByteOrder.nativeOrder());
            long templateBegin = getPointer(templateBuffer, pointerSize);
            
            int locatedHeaderOffset = -1;
            for (int offset = 3 * pointerSize; offset <= 152; offset += pointerSize) {
                if (getPointer(templateBuffer, offset) == templateBegin) {
                    locatedHeaderOffset = offset;
                    break;
                }
            }
            if (locatedHeaderOffset == -1) {
                throw new IllegalStateException("Cannot locate header_ offset");
            }
            headerOffset = locatedHeaderOffset;
            Arrays.fill(templateBytes, headerOffset, 256, (byte) 0);
        } catch (Exception e) {
            throw new ExceptionInInitializerError(e);
        }
    }

    protected InMemoryDexLoaderCore(ByteBuffer[] dexBuffers, String librarySearchPath, ClassLoader parent) {
        super(File.pathSeparator, null, librarySearchPath, parent);
        this.mCookie = openInMemoryDexFiles(dexBuffers);
    }

    @Override
    protected Class<?> findClass(String name) throws ClassNotFoundException {
        Class<?> clazz = defineClass(name, this, mCookie);
        if (clazz == null) {
            throw new ClassNotFoundException("Didn't find class \"" + name + "\"");
        }
        return clazz;
    }

    private Object openInMemoryDexFiles(ByteBuffer[] dexBuffers) {
        try {
            int count = dexBuffers.length;
            mInternalCookie = new long[count + 1];
            mMappedSizes = new long[count + 1];
            long[] dexPointers = new long[count];
            for (int i = 0; i < count; i++) {
                dexPointers[i] = createCookieWithDirectBuffer(dexBuffers[i], i);
            }
            
            if (Build.VERSION.SDK_INT == 21) {
                int vectorBytes = (3 + count) * pointerSize;
                long vectorPointer = mmapRam(vectorBytes, count);
                long arrayStart = vectorPointer + 3L * pointerSize;
                long arrayEnd = arrayStart + (long) count * pointerSize;          
                byte[] vectorBytesArray = new byte[vectorBytes];
                ByteBuffer vectorBuffer = ByteBuffer.wrap(vectorBytesArray).order(ByteOrder.nativeOrder());
                putPointer(vectorBuffer, 0, arrayStart);
                putPointer(vectorBuffer, pointerSize, arrayEnd);
                putPointer(vectorBuffer, 2 * pointerSize, arrayEnd);
                
                for (int i = 0; i < count; i++) {
                    putPointer(vectorBuffer, (3 + i) * pointerSize, dexPointers[i]);
                }
                pokeByteArrayMethod.invoke(null, vectorPointer, vectorBytesArray, 0, vectorBytes);
                return vectorPointer;
            } else if (Build.VERSION.SDK_INT <= 23) {
                return dexPointers;
            } else {
                long[] cookie = new long[count + 1];
                System.arraycopy(dexPointers, 0, cookie, 1, count);
                return cookie;
            }
        } catch (Exception e) {
            throw new RuntimeException(e);
        }
    }

    private long createCookieWithDirectBuffer(ByteBuffer dexBuffer, int slot) throws Exception {
        ByteBuffer duplicate = dexBuffer.duplicate();
        int size = duplicate.remaining();
        byte[] dexBytes = new byte[size];
        duplicate.get(dexBytes);
        
        ByteBuffer dexHeader = ByteBuffer.wrap(dexBytes).order(ByteOrder.LITTLE_ENDIAN);
        if (size < 112 || dexHeader.getInt(0) != 0x0a786564) {
            throw new IllegalArgumentException("Invalid DEX magic");
        }
        
        long structPointer = mmapRam(256 + size, slot);
        long begin = structPointer + 256;
        
        byte[] structBytes = templateBytes.clone();
        ByteBuffer structBuffer = ByteBuffer.wrap(structBytes).order(ByteOrder.nativeOrder());
        
        putPointer(structBuffer, pointerSize, begin);
        putPointer(structBuffer, 2 * pointerSize, size);
        structBuffer.putInt(headerOffset - pointerSize, dexHeader.getInt(8));
        putPointer(structBuffer, headerOffset, begin);
        putPointer(structBuffer, headerOffset + 1 * pointerSize, begin + (dexHeader.getInt(60) & 0xFFFFFFFFL));
        putPointer(structBuffer, headerOffset + 2 * pointerSize, begin + (dexHeader.getInt(68) & 0xFFFFFFFFL));
        putPointer(structBuffer, headerOffset + 3 * pointerSize, begin + (dexHeader.getInt(84) & 0xFFFFFFFFL));
        putPointer(structBuffer, headerOffset + 4 * pointerSize, begin + (dexHeader.getInt(92) & 0xFFFFFFFFL));
        putPointer(structBuffer, headerOffset + 5 * pointerSize, begin + (dexHeader.getInt(76) & 0xFFFFFFFFL));
        putPointer(structBuffer, headerOffset + 6 * pointerSize, begin + (dexHeader.getInt(100) & 0xFFFFFFFFL));
        
        pokeByteArrayMethod.invoke(null, structPointer, structBytes, 0, 256);
        pokeByteArrayMethod.invoke(null, begin, dexBytes, 0, size);
        return structPointer;
    }

    private static Class<?> defineClass(String name, ClassLoader loader, Object cookie) throws ClassNotFoundException {
        try {
            return (Class<?>) (defineMode == 3 
                    ? defineClassNativeMethod.invoke(null, name, loader, cookie, null) 
                    : defineClassNativeMethod.invoke(null, name, loader, cookie));
        } catch (InvocationTargetException e) {
            Throwable cause = e.getCause();
            if (cause instanceof Error) throw (Error) cause;
            if (cause instanceof ClassNotFoundException) throw (ClassNotFoundException) cause;
            return null;
        } catch (Exception e) {
            return null;
        }
    }

    private void closeDexFile() {
        if (mInternalCookie != null) {
            for (int i = 0; i < mInternalCookie.length; i++) {
                if (mInternalCookie[i] != 0) {
                    try {
                        Os.munmap(mInternalCookie[i], mMappedSizes[i]);
                    } catch (Exception ignored) {}
                    mInternalCookie[i] = 0;
                }
            }
        }
    }

    private long mmapRam(long byteCount, int slot) throws Exception {
        long address = Os.mmap(0, byteCount, OsConstants.PROT_READ | OsConstants.PROT_WRITE, OsConstants.MAP_PRIVATE | MAP_ANONYMOUS, NO_FILE_DESCRIPTOR, 0);
        mInternalCookie[slot] = address;
        mMappedSizes[slot] = byteCount;
        return address;
    }

    @Override
    protected void finalize() throws Throwable {
        try {
            closeDexFile();
        } finally {
            super.finalize();
        }
    }

    private static Object getField(Class<?> cls, Object obj, String name) throws Exception {
        Field field = cls.getDeclaredField(name);
        field.setAccessible(true);
        return field.get(obj);
    }

    private static long getPointer(ByteBuffer buffer, int offset) {
        return pointerSize == 8 ? buffer.getLong(offset) : (buffer.getInt(offset) & 0xFFFFFFFFL);
    }

    private static void putPointer(ByteBuffer buffer, int offset, long value) {
        if (pointerSize == 8) {
            buffer.putLong(offset, value);
        } else {
            buffer.putInt(offset, (int) value);
        }
    }
}