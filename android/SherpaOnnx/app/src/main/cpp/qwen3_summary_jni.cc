// JNI bridge for the sherpa-onnx Qwen3 summary C API.

#include <jni.h>
#include <stdint.h>
#include <string.h>

#include <string>

#include "sherpa-onnx/qwen3-summary/qwen3-summary.h"

namespace {

std::string GetStringField(JNIEnv *env, jobject obj, const char *name) {
  jclass cls = env->GetObjectClass(obj);
  jfieldID fid = env->GetFieldID(cls, name, "Ljava/lang/String;");
  auto value = reinterpret_cast<jstring>(env->GetObjectField(obj, fid));
  if (!value) return "";
  const char *p = env->GetStringUTFChars(value, nullptr);
  std::string ans = p ? p : "";
  if (p) env->ReleaseStringUTFChars(value, p);
  env->DeleteLocalRef(value);
  env->DeleteLocalRef(cls);
  return ans;
}

int32_t GetIntField(JNIEnv *env, jobject obj, const char *name) {
  jclass cls = env->GetObjectClass(obj);
  jfieldID fid = env->GetFieldID(cls, name, "I");
  int32_t ans = env->GetIntField(obj, fid);
  env->DeleteLocalRef(cls);
  return ans;
}

int64_t GetLongField(JNIEnv *env, jobject obj, const char *name) {
  jclass cls = env->GetObjectClass(obj);
  jfieldID fid = env->GetFieldID(cls, name, "J");
  int64_t ans = env->GetLongField(obj, fid);
  env->DeleteLocalRef(cls);
  return ans;
}

float GetFloatField(JNIEnv *env, jobject obj, const char *name) {
  jclass cls = env->GetObjectClass(obj);
  jfieldID fid = env->GetFieldID(cls, name, "F");
  float ans = env->GetFloatField(obj, fid);
  env->DeleteLocalRef(cls);
  return ans;
}

bool GetBooleanField(JNIEnv *env, jobject obj, const char *name) {
  jclass cls = env->GetObjectClass(obj);
  jfieldID fid = env->GetFieldID(cls, name, "Z");
  bool ans = env->GetBooleanField(obj, fid) == JNI_TRUE;
  env->DeleteLocalRef(cls);
  return ans;
}

jstring SafeNewStringUTF(JNIEnv *env, const char *text) {
  if (text == nullptr) return env->NewStringUTF("");
  // NewStringUTF will crash if text is not valid modified UTF-8.
  // We use the java.lang.String(byte[], String) constructor instead,
  // which is more lenient and handles standard UTF-8 and truncated sequences.
  jsize len = static_cast<jsize>(strlen(text));
  jbyteArray bytes = env->NewByteArray(len);
  env->SetByteArrayRegion(bytes, 0, len, reinterpret_cast<const jbyte *>(text));
  jclass string_cls = env->FindClass("java/lang/String");
  jmethodID ctor = env->GetMethodID(string_cls, "<init>", "([BLjava/lang/String;)V");
  jstring utf8 = env->NewStringUTF("UTF-8");
  jstring result =
      reinterpret_cast<jstring>(env->NewObject(string_cls, ctor, bytes, utf8));

  env->DeleteLocalRef(utf8);
  env->DeleteLocalRef(string_cls);
  env->DeleteLocalRef(bytes);

  return result;
}

jobject NewResult(JNIEnv *env, const SherpaOnnxQwen3SummaryResult *result) {
  jclass cls = env->FindClass("com/securetalk_android/app/Qwen3SummaryResult");
  jmethodID ctor = env->GetMethodID(cls, "<init>",
                                    "(Ljava/lang/String;IIIILjava/lang/String;D)V");
  jstring text = SafeNewStringUTF(env, result && result->text ? result->text : "");
  jstring error_message = SafeNewStringUTF(
      env, result && result->error_message ? result->error_message : "");

  jobject ans = env->NewObject(
      cls, ctor, text, result ? result->finish_reason : 3,
      result ? result->prompt_tokens : 0, result ? result->generated_tokens : 0,
      result ? result->error_code : 99, error_message,
      result ? result->elapsed_ms : 0.0);

  env->DeleteLocalRef(text);
  env->DeleteLocalRef(error_message);
  env->DeleteLocalRef(cls);
  return ans;
}

struct ProgressCallbackContext {
  JavaVM *vm;
  jobject callback;
  jmethodID on_progress;
};

int32_t OnProgress(int32_t phase, int32_t current, int32_t total,
                   const char *piece, void *user_data) {
  auto *context = reinterpret_cast<ProgressCallbackContext *>(user_data);
  if (!context || !context->vm || !context->callback || !context->on_progress) {
    return 0;
  }

  JNIEnv *env;
  bool attached = false;
  jint res =
      context->vm->GetEnv(reinterpret_cast<void **>(&env), JNI_VERSION_1_6);
  if (res == JNI_EDETACHED) {
    res = context->vm->AttachCurrentThread(&env, nullptr);
    if (res != JNI_OK) return 0;
    attached = true;
  }

  jstring piece_string = SafeNewStringUTF(env, piece);
  jboolean cancel = env->CallBooleanMethod(context->callback, context->on_progress,
                                           phase, current, total, piece_string);
  if (piece_string) env->DeleteLocalRef(piece_string);

  int32_t ans = 0;
  if (env->ExceptionCheck()) {
    env->ExceptionClear();
    ans = 1;  // Cancel on exception
  } else {
    ans = (cancel == JNI_TRUE ? 1 : 0);
  }

  if (attached) context->vm->DetachCurrentThread();
  return ans;
}

SherpaOnnxQwen3SummaryRequest GetRequest(JNIEnv *env, jobject request_obj,
                                         const std::string &text,
                                         const std::string &system_prompt,
                                         const std::string &instruction,
                                         int32_t enable_streaming) {
  SherpaOnnxQwen3SummaryRequest request;
  request.text = text.c_str();
  request.system_prompt = system_prompt.c_str();
  request.instruction = instruction.c_str();
  request.max_new_tokens = GetIntField(env, request_obj, "maxNewTokens");
  request.temperature = GetFloatField(env, request_obj, "temperature");
  request.top_p = GetFloatField(env, request_obj, "topP");
  request.seed = static_cast<uint64_t>(GetLongField(env, request_obj, "seed"));
  request.enable_streaming = enable_streaming;
  return request;
}

}  // namespace

extern "C" JNIEXPORT jlong JNICALL
Java_com_securetalk_1android_app_Qwen3Summary_newFromFile(JNIEnv *env, jobject /*obj*/,
                                                    jobject config_obj) {
  const std::string model_path = GetStringField(env, config_obj, "modelPath");
  const std::string tokenizer_path = GetStringField(env, config_obj, "tokenizerPath");
  const std::string template_base_path =
      GetStringField(env, config_obj, "templateBasePath");

  SherpaOnnxQwen3SummaryConfig config;
  config.model_path = model_path.c_str();
  config.tokenizer_path = tokenizer_path.empty() ? nullptr : tokenizer_path.c_str();
  config.template_base_path =
      template_base_path.empty() ? nullptr : template_base_path.c_str();
  config.context_length = GetIntField(env, config_obj, "contextLength");
  config.max_new_tokens = GetIntField(env, config_obj, "maxNewTokens");
  config.num_threads = GetIntField(env, config_obj, "numThreads");
  config.temperature = GetFloatField(env, config_obj, "temperature");
  config.top_p = GetFloatField(env, config_obj, "topP");
  config.seed = static_cast<uint64_t>(GetLongField(env, config_obj, "seed"));
  config.enable_thinking = GetBooleanField(env, config_obj, "enableThinking") ? 1 : 0;
  config.debug = GetBooleanField(env, config_obj, "debug") ? 1 : 0;

  return reinterpret_cast<jlong>(SherpaOnnxCreateQwen3Summary(&config));
}

extern "C" JNIEXPORT void JNICALL
Java_com_securetalk_1android_app_Qwen3Summary_delete(JNIEnv * /*env*/, jobject /*obj*/,
                                               jlong ptr) {
  SherpaOnnxDestroyQwen3Summary(
      reinterpret_cast<const SherpaOnnxQwen3Summary *>(ptr));
}

extern "C" JNIEXPORT jobject JNICALL
Java_com_securetalk_1android_app_Qwen3Summary_generate(JNIEnv *env, jobject /*obj*/,
                                                 jlong ptr,
                                                 jobject request_obj) {
  const std::string text = GetStringField(env, request_obj, "text");
  const std::string system_prompt = GetStringField(env, request_obj, "systemPrompt");
  const std::string instruction = GetStringField(env, request_obj, "instruction");

  SherpaOnnxQwen3SummaryRequest request =
      GetRequest(env, request_obj, text, system_prompt, instruction, 0);

  const auto *summary = reinterpret_cast<const SherpaOnnxQwen3Summary *>(ptr);
  const SherpaOnnxQwen3SummaryResult *result =
      SherpaOnnxQwen3SummaryGenerate(summary, &request);
  jobject ans = NewResult(env, result);
  if (result) SherpaOnnxDestroyQwen3SummaryResult(result);
  return ans;
}

extern "C" JNIEXPORT jobject JNICALL
Java_com_securetalk_1android_app_Qwen3Summary_generateWithProgress(
    JNIEnv *env, jobject /*obj*/, jlong ptr, jobject request_obj,
    jobject callback_obj) {
  const std::string text = GetStringField(env, request_obj, "text");
  const std::string system_prompt = GetStringField(env, request_obj, "systemPrompt");
  const std::string instruction = GetStringField(env, request_obj, "instruction");

  SherpaOnnxQwen3SummaryRequest request =
      GetRequest(env, request_obj, text, system_prompt, instruction, 1);

  jclass callback_class = env->GetObjectClass(callback_obj);
  jmethodID on_progress = env->GetMethodID(
      callback_class, "onProgress", "(IIILjava/lang/String;)Z");
  env->DeleteLocalRef(callback_class);

  JavaVM *vm;
  env->GetJavaVM(&vm);
  jobject global_callback = env->NewGlobalRef(callback_obj);

  ProgressCallbackContext context{vm, global_callback, on_progress};
  const auto *summary = reinterpret_cast<const SherpaOnnxQwen3Summary *>(ptr);
  const SherpaOnnxQwen3SummaryResult *result =
      SherpaOnnxQwen3SummaryGenerateWithProgressCallback(
          summary, &request, OnProgress, &context);

  env->DeleteGlobalRef(global_callback);

  jobject ans = NewResult(env, result);
  if (result) SherpaOnnxDestroyQwen3SummaryResult(result);
  return ans;
}

extern "C" JNIEXPORT void JNICALL
Java_com_securetalk_1android_app_Qwen3Summary_cancel(JNIEnv * /*env*/, jobject /*obj*/,
                                               jlong ptr) {
  SherpaOnnxQwen3SummaryCancel(
      reinterpret_cast<const SherpaOnnxQwen3Summary *>(ptr));
}

