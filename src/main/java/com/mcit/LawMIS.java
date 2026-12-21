package com.mcit;

import com.mcit.config.StartupConfiguration;
import org.springframework.boot.SpringApplication;
import org.springframework.boot.autoconfigure.SpringBootApplication;
import org.springframework.scheduling.annotation.EnableScheduling;

@SpringBootApplication(scanBasePackages = "com.mcit")
@EnableScheduling
public class LawMIS {

	public static void main(String[] args) {
		var application = new SpringApplication(LawMIS.class);
		application.addInitializers(context -> StartupConfiguration.validate(context.getEnvironment()));
		application.run(args);
	}

	

}
