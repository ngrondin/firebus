package io.firebus.aws;


import java.io.IOException;
import java.io.InputStream;
import java.time.Duration;
import java.util.HashMap;
import java.util.Map;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.ThreadFactory;

import io.firebus.Payload;
import io.firebus.StreamEndpoint;
import io.firebus.adapters.Adapter;
import io.firebus.data.DataMap;
import io.firebus.exceptions.FunctionErrorException;
import io.firebus.information.ServiceInformation;
import io.firebus.information.StreamInformation;
import io.firebus.interfaces.ServiceProvider;
import io.firebus.interfaces.StreamProvider;
import io.firebus.logging.Logger;
import io.firebus.utils.StreamSender;
import software.amazon.awssdk.auth.credentials.AwsBasicCredentials;
import software.amazon.awssdk.auth.credentials.StaticCredentialsProvider;
import software.amazon.awssdk.core.sync.RequestBody;
import software.amazon.awssdk.http.apache.ApacheHttpClient;
import software.amazon.awssdk.regions.Region;
import software.amazon.awssdk.services.s3.S3Client;
import software.amazon.awssdk.services.s3.model.DeleteObjectRequest;
import software.amazon.awssdk.services.s3.model.GetObjectRequest;
import software.amazon.awssdk.services.s3.model.PutObjectRequest;
import software.amazon.awssdk.services.s3.model.S3Exception;

/**
 * Files in an S3 bucket folder.
 * - stream "get" and "put": read or write one file
 * - service "delete": remove one file, {"action":"delete", "filename":...}
 */
public class S3StreamAdapter extends Adapter implements StreamProvider, ServiceProvider {
	protected Region region;
	protected String bucketName;
	protected String folder;
	protected S3Client s3Client;
	protected ExecutorService streamAcceptExecutor;

	public S3StreamAdapter(DataMap c) {
		super(c);
		bucketName = config.getString("bucket");
		folder = config.getString("folder");
		String regionName = config.getString("region");
		region = Region.of(regionName);
		String accessKey = config.getString("accesskey");
		String secretKey = config.getString("secretkey");
		s3Client = S3Client.builder()
            .region(region)
            .credentialsProvider(StaticCredentialsProvider.create(AwsBasicCredentials.create(accessKey, secretKey)))
            .httpClient(ApacheHttpClient.builder()
                .socketTimeout(Duration.ofSeconds(30))              
                .connectionTimeout(Duration.ofSeconds(5))           
                .connectionAcquisitionTimeout(Duration.ofSeconds(5)) 
                .maxConnections(100)                                 
                .build())
            .build();
		streamAcceptExecutor = Executors.newFixedThreadPool(8, new ThreadFactory() {
			protected int count;
			public Thread newThread(Runnable r) {
				Thread t = new Thread(r, "fb-s3stream-" + count++);
				t.setDaemon(true);
				return t;
			}
		});
	}

	public Payload acceptStream(Payload payload, final StreamEndpoint streamEndpoint) throws FunctionErrorException {
		try {
			DataMap request = payload.getDataMapOrNull();
			if(request == null) request = new DataMap();
			String action = request.getString("action");
			final String fileName = request.getString("filename");
			final String filePath = (folder != null ? folder + "/" : "") + fileName;
			
			if(action.equals("get")) {
				GetObjectRequest getObjectRequest = GetObjectRequest.builder().bucket(bucketName).key(filePath)
					.overrideConfiguration(o -> o.apiCallTimeout(Duration.ofSeconds(15)))
					.build();
				streamAcceptExecutor.execute(new Runnable() {
					public void run() {
						openFileStream(getObjectRequest, fileName, streamEndpoint);
					}
				});
				return null;
			} else if(action.equals("put")) {
				final io.firebus.utils.InputStream is = new io.firebus.utils.InputStream(streamEndpoint);
				final int size = is.available();
				Logger.info("fb.adapter.aws.s3.put", new DataMap("file", fileName, "size", size, "available", is.available(), "read", is.getTotalRead()));
				Map<String, String> metadata = new HashMap<String, String>();
				if(payload.metadata.containsKey("mime")) 
			        metadata.put("content-type", payload.metadata.get("mime"));
				PutObjectRequest objectRequest = PutObjectRequest.builder().bucket(bucketName).key(filePath).metadata(metadata).build();
				new Thread(new Runnable() {
					public void run() {
						try {
							s3Client.putObject(objectRequest, RequestBody.fromInputStream(is, size));
						} catch(Exception e) {
							Logger.severe("fb.adapter.aws.s3.put", new DataMap("file", fileName, "size", size, "available", is.available(), "read", is.getTotalRead()), e);
						}				        
					}
				}).start();				
				return null;
			} else {
				throw new FunctionErrorException("No action provided");
			}
		} catch(S3Exception e) {
			Logger.severe("fb.adapter.aws.s3.accept", e);
			throw new FunctionErrorException("Error calling S3 service", e, e.statusCode());
		} 
	}

	protected void openFileStream(GetObjectRequest getObjectRequest, String fileName, StreamEndpoint streamEndpoint) {
		if(streamEndpoint.isClosed()) return; 
		InputStream is = null;
		try {
			is = s3Client.getObject(getObjectRequest);
			if(streamEndpoint.isClosed()) {
				closeQuietly(is);
				return;
			}
			new StreamSender(is, streamEndpoint, new StreamSender.CompletionListener() {
				public void completed(byte[] bytes) {

				}

				public void error(Throwable error) {
					Logger.severe("fb.adapter.aws.s3.errorsending", new DataMap("file", fileName), error);
				}
			});
			is = null; //Ownership of the stream is transferred to the StreamSender
		} catch(S3Exception e) {
			closeQuietly(is);
			Logger.severe("fb.adapter.aws.s3.getstream", new DataMap("file", fileName, "status", e.statusCode()), e);
			streamEndpoint.error(new FunctionErrorException("Error calling S3 service", e, e.statusCode()));
		} catch(IOException e) {
			closeQuietly(is);
			Logger.severe("fb.adapter.aws.s3.getstream", new DataMap("file", fileName), e);
			streamEndpoint.error(new FunctionErrorException("Error streaming file", e));
		} catch(Exception e) {
			closeQuietly(is);
			Logger.severe("fb.adapter.aws.s3.getstream", new DataMap("file", fileName), e);
			streamEndpoint.error(new FunctionErrorException("Error streaming file", e));
		}
	}

	protected void closeQuietly(InputStream is) {
		if(is != null) {
			try {
				is.close();
			} catch(Exception e) { }
		}
	}

	public Payload service(Payload payload) throws FunctionErrorException {
		DataMap request = payload.getDataMapOrNull();
		if(request == null || !"delete".equals(request.getString("action")) || request.getString("filename") == null)
			throw new FunctionErrorException("Only the delete action with a filename is supported");
		String fileName = request.getString("filename");
		String filePath = (folder != null ? folder + "/" : "") + fileName;
		boolean ignoreMissing = request.getBoolean("ignoremissing");
		try {
			s3Client.deleteObject(DeleteObjectRequest.builder().bucket(bucketName).key(filePath).build());
			return new Payload(new DataMap("result", "ok"));
		} catch(S3Exception e) {
			if(ignoreMissing && isMissingFile(e))
				return new Payload(new DataMap("result", "missing"));
			throw new FunctionErrorException("Error deleting file " + fileName, e, e.statusCode());
		}
	}

	private boolean isMissingFile(S3Exception e) {
		if(e.statusCode() == 404)
			return true;
		String code = e.awsErrorDetails().errorCode();
		return "NoSuchKey".equals(code) || "NotFound".equals(code);
	}

	public ServiceInformation getServiceInformation() {
		return null;
	}

	public int getStreamIdleTimeout() {
		return 15000;
	}

	public StreamInformation getStreamInformation() {
		return null;
	}

}
